// SPDX-License-Identifier: GPL-3.0-only
import Foundation
import Network

/// In-process 127.0.0.1 HTTP/1.1 Range proxy that fetches encrypted MP4 segments from upstream CDN,
/// decrypts the `moov` header & AES-128-CTR sample bytes on the fly, and feeds native AVPlayer
/// standard H.264/HEVC MP4 bytes for hardware decoding and instant seeking.
final class LocalVideoProxy: @unchecked Sendable {
    static let shared = LocalVideoProxy()

    private struct StreamSlot: Sendable {
        let primaryUrl: URL
        let backupUrl: URL?
        let key: Data?
        let totalSize: Int64
        let prepared: MediaCrypto.Prepared
    }

    private let queue = DispatchQueue(label: "com.mowanduanju.ios.video-proxy", qos: .userInitiated, attributes: .concurrent)
    private let stateLock = NSLock()
    private var listener: NWListener?
    private var port: UInt16 = 0
    private var slots: [String: StreamSlot] = [:]

    private let cdnSession: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 45
        cfg.httpShouldSetCookies = false
        return URLSession(configuration: cfg)
    }()

    private init() {}

    /// Ensures the local loopback listener is up, fetches & prepares the MP4 header, and returns a local `http://127.0.0.1:<port>/stream/<token>.mp4` URL for AVPlayer.
    func prepareStream(for rendition: Rendition) async throws -> URL {
        guard let primary = URL(string: rendition.url) else {
            throw NSError(domain: "MowanProxy", code: -1, userInfo: [NSLocalizedDescriptionKey: "播放地址无效"])
        }
        let backup = rendition.backupUrl.flatMap(URL.init(string:))
        let listenPort = try await ensureListening()

        // Fetch initial 256 KiB to locate and decrypt `moov` header (with backup URL fallback)
        let (headerBytes, totalSize, activePrimary, activeBackup) = try await fetchHeaderPrefix(
            primary: primary,
            backup: backup,
            encrypted: rendition.key != nil
        )
        let prepared: MediaCrypto.Prepared
        if let key = rendition.key {
            prepared = try MediaCrypto.prepare(headerBytes, key: key)
        } else {
            prepared = MediaCrypto.Prepared(header: headerBytes, samples: [])
        }

        let token = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        let slot = StreamSlot(
            primaryUrl: activePrimary,
            backupUrl: activeBackup,
            key: rendition.key,
            totalSize: totalSize,
            prepared: prepared
        )
        stateLock.lock()
        // Keep only the latest 3 streams in memory to bound RAM usage
        if slots.count >= 3, let oldest = slots.keys.first {
            slots.removeValue(forKey: oldest)
        }
        slots[token] = slot
        stateLock.unlock()

        return URL(string: "http://127.0.0.1:\(listenPort)/stream/\(token).mp4")!
    }

    func clearSlots() {
        stateLock.lock()
        slots.removeAll()
        stateLock.unlock()
    }

    // MARK: - Loopback Listener

    private func ensureListening() async throws -> UInt16 {
        stateLock.lock()
        let existingPort = port
        let existingListener = listener
        stateLock.unlock()
        if existingPort != 0, existingListener != nil { return existingPort }

        final class OnceGate: @unchecked Sendable {
            private let lock = NSLock()
            private var done = false
            func tryAcquire() -> Bool {
                lock.lock()
                defer { lock.unlock() }
                if done { return false }
                done = true
                return true
            }
        }

        return try await withCheckedThrowingContinuation { continuation in
            let params = NWParameters.tcp
            params.requiredLocalEndpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: .any)
            do {
                let nw = try NWListener(using: params)
                let gate = OnceGate()
                nw.stateUpdateHandler = { [weak self] state in
                    guard let self else { return }
                    switch state {
                    case .ready:
                        if let bound = nw.port?.rawValue, bound != 0 {
                            self.stateLock.lock()
                            self.listener = nw
                            self.port = bound
                            self.stateLock.unlock()
                            if gate.tryAcquire() {
                                continuation.resume(returning: bound)
                            }
                        }
                    case let .failed(err):
                        if gate.tryAcquire() {
                            continuation.resume(throwing: err)
                        }
                    default:
                        break
                    }
                }
                nw.newConnectionHandler = { [weak self] conn in
                    self?.handleConnection(conn)
                }
                nw.start(queue: queue)
            } catch {
                continuation.resume(throwing: error)
            }
        }
    }

    private func handleConnection(_ conn: NWConnection) {
        conn.start(queue: queue)
        receiveHTTPRequest(on: conn, buffer: Data())
    }

    private func receiveHTTPRequest(on conn: NWConnection, buffer: Data) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 16_384) { [weak self] data, _, isComplete, error in
            guard let self else { conn.cancel(); return }
            if let error {
                _ = error
                conn.cancel()
                return
            }
            var acc = buffer
            if let data { acc.append(data) }
            let delimiter = Data([13, 10, 13, 10])
            if let headerRange = acc.range(of: delimiter) {
                let headerData = acc.subdata(in: 0..<headerRange.lowerBound)
                Task { await self.serveRequest(headerData: headerData, on: conn) }
            } else if isComplete || acc.count > 32_768 {
                conn.cancel()
            } else {
                self.receiveHTTPRequest(on: conn, buffer: acc)
            }
        }
    }

    private func serveRequest(headerData: Data, on conn: NWConnection) async {
        defer { conn.cancel() }
        guard let text = String(data: headerData, encoding: .utf8) else { return }
        let lines = text.components(separatedBy: "\r\n")
        guard let requestLine = lines.first else { return }
        let parts = requestLine.split(separator: " ")
        guard parts.count >= 2 else { return }
        let method = String(parts[0]).uppercased()
        let path = String(parts[1])

        guard path.hasPrefix("/stream/"), path.hasSuffix(".mp4") else {
            await sendRaw("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", on: conn)
            return
        }
        let token = String(path.dropFirst("/stream/".count).dropLast(".mp4".count))
        stateLock.lock()
        let slot = slots[token]
        stateLock.unlock()
        guard let slot else {
            await sendRaw("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", on: conn)
            return
        }

        // Parse optional Range header
        var reqStart: Int64 = 0
        var reqEnd: Int64 = slot.totalSize - 1
        var isRange = false
        for line in lines.dropFirst() {
            if line.lowercased().hasPrefix("range:") {
                let val = line.dropFirst(6).trimmingCharacters(in: .whitespaces)
                if val.hasPrefix("bytes=") {
                    let span = val.dropFirst(6).split(separator: "-", omittingEmptySubsequences: false)
                    if span.count == 2 {
                        let s = Int64(span[0]) ?? 0
                        let e = span[1].isEmpty ? (slot.totalSize - 1) : (Int64(span[1]) ?? (slot.totalSize - 1))
                        reqStart = max(0, s)
                        reqEnd = min(slot.totalSize - 1, e)
                        isRange = true
                    }
                }
            }
        }
        guard reqStart <= reqEnd, reqStart < slot.totalSize else {
            await sendRaw("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(slot.totalSize)\r\nConnection: close\r\n\r\n", on: conn)
            return
        }

        let contentLen = reqEnd - reqStart + 1
        let statusLine = isRange ? "HTTP/1.1 206 Partial Content" : "HTTP/1.1 200 OK"
        var head = "\(statusLine)\r\n"
        head += "Content-Type: video/mp4\r\n"
        head += "Accept-Ranges: bytes\r\n"
        head += "Content-Length: \(contentLen)\r\n"
        if isRange {
            head += "Content-Range: bytes \(reqStart)-\(reqEnd)/\(slot.totalSize)\r\n"
        }
        head += "Connection: close\r\n\r\n"
        guard await sendData(Data(head.utf8), on: conn) else { return }
        if method == "HEAD" { return }

        // Stream requested range in 512 KiB chunks, serving moov header instantly from RAM
        let chunkMax: Int64 = 512 * 1024
        var cursor = reqStart
        let headerLen = Int64(slot.prepared.header.count)

        while cursor <= reqEnd {
            let chunkEnd = min(reqEnd, cursor + chunkMax - 1)
            do {
                let chunkData: Data
                if cursor < headerLen && chunkEnd < headerLen {
                    chunkData = slot.prepared.header.subdata(in: Int(cursor)..<Int(chunkEnd + 1))
                } else {
                    let raw = try await fetchCDNRange(primary: slot.primaryUrl, backup: slot.backupUrl, start: cursor, end: chunkEnd)
                    chunkData = try MediaCrypto.decrypt(raw, start: cursor, key: slot.key, prepared: slot.prepared)
                }
                guard await sendData(chunkData, on: conn) else { return }
                cursor = chunkEnd + 1
            } catch {
                return
            }
        }
    }

    private func sendRaw(_ s: String, on conn: NWConnection) async {
        _ = await sendData(Data(s.utf8), on: conn)
    }

    private func sendData(_ data: Data, on conn: NWConnection) async -> Bool {
        await withCheckedContinuation { cont in
            conn.send(content: data, completion: .contentProcessed { err in
                cont.resume(returning: err == nil)
            })
        }
    }

    // MARK: - CDN Range Fetching

    private func fetchHeaderPrefix(
        primary: URL,
        backup: URL?,
        encrypted: Bool
    ) async throws -> (Data, Int64, URL, URL?) {
        let urls: [(URL, URL?)] = backup != nil ? [(primary, backup), (backup!, nil)] : [(primary, nil)]
        var lastErr: Error = NSError(domain: "MowanProxy", code: -2, userInfo: [NSLocalizedDescriptionKey: "无法读取视频流"])
        for (active, alt) in urls {
            do {
                let (firstChunk, total) = try await fetchCDNRangeWithTotal(url: active, start: 0, end: 256 * 1024 - 1)
                if !encrypted {
                    return (firstChunk, total, active, alt)
                }
                let needed = try MediaCrypto.headerEnd(firstChunk, total: total)
                if needed <= firstChunk.count {
                    return (firstChunk.subdata(in: 0..<needed), total, active, alt)
                }
                let (rest, _) = try await fetchCDNRangeWithTotal(url: active, start: Int64(firstChunk.count), end: Int64(needed - 1))
                var full = firstChunk
                full.append(rest)
                return (full, total, active, alt)
            } catch {
                lastErr = error
            }
        }
        throw lastErr
    }

    private func fetchCDNRange(primary: URL, backup: URL?, start: Int64, end: Int64) async throws -> Data {
        do {
            return try await fetchCDNRangeWithTotal(url: primary, start: start, end: end).0
        } catch {
            if let backup {
                return try await fetchCDNRangeWithTotal(url: backup, start: start, end: end).0
            }
            throw error
        }
    }

    private func fetchCDNRangeWithTotal(url: URL, start: Int64, end: Int64) async throws -> (Data, Int64) {
        var req = URLRequest(url: url)
        req.setValue(VendorConstants.videoUA, forHTTPHeaderField: "User-Agent")
        req.setValue("https://novel.snssdk.com/", forHTTPHeaderField: "Referer")
        req.setValue("bytes=\(start)-\(end)", forHTTPHeaderField: "Range")
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        let (data, resp) = try await cdnSession.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw NSError(domain: "MowanProxy", code: -3, userInfo: [NSLocalizedDescriptionKey: "视频服务器无响应"])
        }
        if http.statusCode == 206, let cr = http.value(forHTTPHeaderField: "Content-Range") {
            // bytes start-end/total
            if let slash = cr.lastIndex(of: "/"), let total = Int64(cr[cr.index(after: slash)...]) {
                return (data, total)
            }
        }
        if http.statusCode == 200 {
            let total = http.expectedContentLength > 0 ? http.expectedContentLength : Int64(data.count)
            let lo = Int(min(start, Int64(data.count)))
            let hi = Int(min(end + 1, Int64(data.count)))
            return (data.subdata(in: lo..<hi), total)
        }
        throw NSError(domain: "MowanProxy", code: http.statusCode, userInfo: [NSLocalizedDescriptionKey: "视频分段读取失败（HTTP \(http.statusCode)）"])
    }
}
