// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Exact Swift port of `MediaCrypto.kt`:
/// - `deriveKey`: decodes upstream `spade_a` into the 16-byte AES-128 content key.
/// - `decryptUrl`: decodes `main_url` using `key_seed`.
/// - `prepare` & `decrypt`: parses ISO BMFF `moov` (`saiz`/`saio`/`stsz`/`stsc`/`stco`/`co64`),
///   rewrites `encv`/`enca` -> original `frma` codec + `sinf` -> `free`, and performs on-the-fly
///   AES-128-CTR sample & subsample decryption across any byte range.
enum MediaCrypto {
    struct Sample: Sendable {
        let start: Int64
        let end: Int64
        let iv: Data
        let encryptedOffset: Int64
    }

    struct Prepared: Sendable {
        let header: Data
        let samples: [Sample]
    }

    struct Box {
        let start: Int
        let end: Int
        let body: Int
        let type: String
    }

    enum CryptoError: LocalizedError {
        case message(String)
        var errorDescription: String? {
            if case let .message(s) = self { return s }
            return nil
        }
    }

    static func deriveKey(_ value: String) throws -> Data {
        guard let rawData = CryptoPrimitives.decodeBase64Lenient(value), rawData.count >= 3 else {
            throw CryptoError.message("内容密钥格式异常")
        }
        let raw = [UInt8](rawData)
        let xorLen = Int(raw[0] ^ raw[1] ^ raw[2])
        let length = min(raw.count - xorLen + 47, raw.count - 1)
        guard length >= 33 else { throw CryptoError.message("内容密钥长度异常") }
        var work = Array(raw[1..<(1 + length)])
        var a = 85
        var b = 246
        for i in 0..<work.count {
            let old = Int(work[i])
            let previous = (i & 1) != 0 ? a : b
            if (i & 1) != 0 { a = old } else { b = old }
            let val = (-21 - i.nonzeroBitCount + (previous ^ old)) & 0xFF
            work[i] = UInt8(val)
        }
        guard let hexStr = String(bytes: work[1..<33], encoding: .ascii), hexStr.count == 32 else {
            throw CryptoError.message("内容密钥解码失败")
        }
        let key = CryptoPrimitives.hexDecode(hexStr)
        guard key.count == 16 else { throw CryptoError.message("内容密钥长度无效") }
        return key
    }

    static func decryptUrl(_ value: String, seed: Data) throws -> String {
        guard let rawData = CryptoPrimitives.decodeBase64Lenient(value),
              rawData.count >= 20,
              rawData[0] == 0xa8, rawData[2] == 1, rawData[3] == 0 else {
            throw CryptoError.message("加密地址格式异常")
        }
        let constants = CryptoPrimitives.hexDecode(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
        )
        var shaIn = CryptoPrimitives.sha512(seed)
        shaIn.append(constants)
        let h = CryptoPrimitives.sha512(shaIn)
        let encLen = ((rawData.count - 4) / 16) * 16
        guard encLen > 0 else { throw CryptoError.message("加密地址内容为空") }
        let bytes = try CryptoPrimitives.aesCBCCrypt(
            encrypt: false,
            pkcs7Padding: false,
            key: h.subdata(in: 0..<16),
            iv: h.subdata(in: 16..<32),
            data: rawData.subdata(in: 4..<(4 + encLen))
        )
        var end = bytes.count
        if let last = bytes.last {
            let pad = Int(last)
            if pad >= 1 && pad <= 16 && pad <= end { end -= pad }
        }
        while end > 0 && bytes[end - 1] == 0 { end -= 1 }
        return String(data: bytes.subdata(in: 0..<end), encoding: .utf8) ?? ""
    }

    static func box(_ data: Data, at: Int, limit: Int? = nil) -> Box? {
        let lim = limit ?? data.count
        guard at >= 0, at + 8 <= lim else { return nil }
        var size = Int64(CryptoPrimitives.readU32BE(data, at: at))
        var header = 8
        if size == 1 {
            guard at + 16 <= lim else { return nil }
            size = CryptoPrimitives.readI64BE(data, at: at + 8)
            header = 16
        }
        if size == 0 { size = Int64(lim - at) }
        guard size >= Int64(header), size <= Int64(lim - at) else { return nil }
        let type = String(data: data.subdata(in: (at + 4)..<(at + 8)), encoding: .ascii) ?? ""
        return Box(start: at, end: at + Int(size), body: at + header, type: type)
    }

    static func find(_ data: Data, type: String, start: Int, limit: Int) -> Box? {
        guard limit - 8 >= start, let firstByte = type.utf8.first else { return nil }
        for at in start...(limit - 8) {
            if data[at + 4] == firstByte {
                if let b = box(data, at: at, limit: limit), b.type == type {
                    return b
                }
            }
        }
        return nil
    }

    static func headerEnd(_ first: Data, total: Int64) throws -> Int {
        guard first.count >= 16,
              String(data: first.subdata(in: 4..<8), encoding: .ascii) == "ftyp" else {
            throw CryptoError.message("不支持的视频容器")
        }
        let ftyp = Int64(CryptoPrimitives.readU32BE(first, at: 0))
        guard ftyp >= 8, ftyp + 8 <= Int64(first.count),
              String(data: first.subdata(in: (Int(ftyp) + 4)..<(Int(ftyp) + 8)), encoding: .ascii) == "moov" else {
            throw CryptoError.message("视频索引不在文件开头")
        }
        let size = Int64(CryptoPrimitives.readU32BE(first, at: Int(ftyp)))
        let end = ftyp + size
        guard size >= 8, end <= total, end <= 8 * 1024 * 1024 else {
            throw CryptoError.message("视频索引大小异常")
        }
        return Int(end)
    }

    static func prepare(_ data: Data, key: Data?) throws -> Prepared {
        guard key != nil else { return Prepared(header: data, samples: []) }
        let moovOffset = Int(CryptoPrimitives.readU32BE(data, at: 0))
        guard let moov = box(data, at: moovOffset), moov.type == "moov" else {
            throw CryptoError.message("视频索引不完整")
        }
        var samples: [Sample] = []
        var header = data
        var cursor = moov.body

        func readCount(at pos: Int, limit: Int) throws -> Int {
            guard pos + 4 <= limit else { throw CryptoError.message("索引越界") }
            let v = CryptoPrimitives.readU32BE(data, at: pos)
            guard v <= 200_000 else { throw CryptoError.message("索引数量过大") }
            return Int(v)
        }

        while cursor < moov.end {
            guard let track = box(data, at: cursor, limit: moov.end) else {
                throw CryptoError.message("视频轨道格式异常")
            }
            cursor = track.end
            guard track.type == "trak",
                  let stbl = find(data, type: "stbl", start: track.body, limit: track.end),
                  let saiz = find(data, type: "saiz", start: stbl.body, limit: stbl.end) else { continue }
            guard let saio = find(data, type: "saio", start: stbl.body, limit: stbl.end),
                  let stsz = find(data, type: "stsz", start: stbl.body, limit: stbl.end),
                  let stsc = find(data, type: "stsc", start: stbl.body, limit: stbl.end),
                  let chunks = find(data, type: "stco", start: stbl.body, limit: stbl.end)
                      ?? find(data, type: "co64", start: stbl.body, limit: stbl.end) else {
                throw CryptoError.message("视频加密索引缺失")
            }

            let n = try readCount(at: stsz.body + 8, limit: stsz.end)
            let defaultSize = Int64(CryptoPrimitives.readU32BE(data, at: stsz.body + 4))
            if defaultSize == 0 && Int64(stsz.body + 12) + Int64(n) * 4 > Int64(stsz.end) {
                throw CryptoError.message("样本索引截断")
            }
            let sizes: [Int64] = (0..<n).map { i in
                defaultSize > 0 ? defaultSize : Int64(CryptoPrimitives.readU32BE(data, at: stsz.body + 12 + i * 4))
            }

            let chunkCount = try readCount(at: chunks.body + 4, limit: chunks.end)
            let width = chunks.type == "co64" ? 8 : 4
            if Int64(chunks.body + 8) + Int64(chunkCount) * Int64(width) > Int64(chunks.end) {
                throw CryptoError.message("块偏移截断")
            }
            let offsets: [Int64] = (0..<chunkCount).map { i in
                width == 8
                    ? CryptoPrimitives.readI64BE(data, at: chunks.body + 8 + i * 8)
                    : Int64(CryptoPrimitives.readU32BE(data, at: chunks.body + 8 + i * 4))
            }

            let entryCount = try readCount(at: stsc.body + 4, limit: stsc.end)
            guard entryCount > 0, Int64(stsc.body + 8) + Int64(entryCount) * 12 <= Int64(stsc.end) else {
                throw CryptoError.message("块索引截断")
            }
            let entries: [(Int64, Int64)] = (0..<entryCount).map { i in
                (
                    Int64(CryptoPrimitives.readU32BE(data, at: stsc.body + 8 + i * 12)),
                    Int64(CryptoPrimitives.readU32BE(data, at: stsc.body + 12 + i * 12))
                )
            }

            let saizFlags = CryptoPrimitives.readU32BE(data, at: saiz.body)
            let sizeBase = saiz.body + 4 + ((saizFlags & 1) != 0 ? 8 : 0)
            guard sizeBase + 5 <= saiz.end else { throw CryptoError.message("辅助索引截断") }
            let auxDefault = Int(data[sizeBase])
            let auxCount = try readCount(at: sizeBase + 1, limit: saiz.end)
            guard auxCount == n, (auxDefault > 0 || sizeBase + 5 + n <= saiz.end) else {
                throw CryptoError.message("辅助索引数量不一致")
            }
            let auxSizes: [Int] = (0..<n).map { i in
                auxDefault > 0 ? auxDefault : Int(data[sizeBase + 5 + i])
            }

            let saioFlags = CryptoPrimitives.readU32BE(data, at: saio.body)
            let offsetBase = saio.body + 4 + ((saioFlags & 1) != 0 ? 8 : 0)
            let offsetWidth = data[saio.body] == 1 ? 8 : 4
            guard try readCount(at: offsetBase, limit: saio.end) == 1,
                  offsetBase + 4 + offsetWidth <= saio.end else {
                throw CryptoError.message("不支持的辅助索引布局")
            }
            var aux: Int64 = offsetWidth == 8
                ? CryptoPrimitives.readI64BE(data, at: offsetBase + 4)
                : Int64(CryptoPrimitives.readU32BE(data, at: offsetBase + 4))
            let auxTotal = auxSizes.reduce(Int64(0)) { $0 + Int64($1) }
            guard aux >= 0, aux + auxTotal <= Int64(data.count) else {
                throw CryptoError.message("辅助数据超出索引范围")
            }

            var sampleIndex = 0
            var entry = 0
            for chunk in 0..<offsets.count {
                while entry + 1 < entries.count && entries[entry + 1].0 <= Int64(chunk + 1) {
                    entry += 1
                }
                let cnt = Int(entries[entry].1)
                guard cnt <= n - sampleIndex, entries[entry].0 <= Int64(chunk + 1) else {
                    throw CryptoError.message("样本与块数量不一致")
                }
                var position = offsets[chunk]
                for _ in 0..<cnt {
                    let length = sizes[sampleIndex]
                    let auxSize = auxSizes[sampleIndex]
                    guard position >= 0, length > 0, position <= Int64.max - length, auxSize >= 8 else {
                        throw CryptoError.message("样本索引异常")
                    }
                    var iv = data.subdata(in: Int(aux)..<(Int(aux) + 8))
                    iv.append(Data(count: 8))
                    if auxSize == 8 {
                        samples.append(Sample(start: position, end: position + length, iv: iv, encryptedOffset: 0))
                    } else {
                        guard auxSize >= 10 else { throw CryptoError.message("不支持的加密样本格式") }
                        let subs = (Int(data[Int(aux) + 8]) << 8) | Int(data[Int(aux) + 9])
                        guard auxSize == 10 + subs * 6 else { throw CryptoError.message("加密子样本索引异常") }
                        var offset = position
                        var encrypted: Int64 = 0
                        for sub in 0..<subs {
                            let at = Int(aux) + 10 + sub * 6
                            let clear = Int64((Int(data[at]) << 8) | Int(data[at + 1]))
                            let sz = Int64(CryptoPrimitives.readU32BE(data, at: at + 2))
                            offset += clear
                            guard offset + sz <= position + length else {
                                throw CryptoError.message("加密子样本越界")
                            }
                            if sz > 0 {
                                samples.append(Sample(start: offset, end: offset + sz, iv: iv, encryptedOffset: encrypted))
                            }
                            encrypted += sz
                            offset += sz
                        }
                        guard offset == position + length else { throw CryptoError.message("加密子样本长度异常") }
                    }
                    position += length
                    aux += Int64(auxSize)
                    sampleIndex += 1
                }
            }
            guard sampleIndex == n else { throw CryptoError.message("视频样本不完整") }

            // Rewrite encv/enca -> original frma codec, sinf -> free
            var at = stbl.body
            while at + 8 <= stbl.end {
                guard let sinf = find(data, type: "sinf", start: at, limit: stbl.end) else { break }
                guard let frma = find(data, type: "frma", start: sinf.body, limit: sinf.end),
                      frma.body + 4 <= frma.end else {
                    throw CryptoError.message("原始编码格式缺失")
                }
                let original = data.subdata(in: frma.body..<(frma.body + 4))
                var entryAt = sinf.start - 1
                while entryAt >= stbl.body {
                    let t = String(data: data.subdata(in: entryAt..<(entryAt + 4)), encoding: .ascii)
                    if t == "encv" || t == "enca" {
                        header.replaceSubrange(entryAt..<(entryAt + 4), with: original)
                        break
                    }
                    entryAt -= 1
                }
                header.replaceSubrange((sinf.start + 4)..<(sinf.start + 8), with: Data("free".utf8))
                if sinf.end > sinf.body {
                    header.replaceSubrange(sinf.body..<sinf.end, with: Data(count: sinf.end - sinf.body))
                }
                at = sinf.end
            }
        }

        guard !samples.isEmpty else { throw CryptoError.message("视频加密索引不可用") }
        let sorted = samples.sorted { $0.start < $1.start }
        for i in 0..<(sorted.count - 1) {
            guard sorted[i].end <= sorted[i + 1].start else {
                throw CryptoError.message("视频样本重叠")
            }
        }
        return Prepared(header: header, samples: sorted)
    }

    private static func computeCtrIV(baseIV: Data, blockOffset: Int64) -> Data {
        var out = [UInt8](repeating: 0, count: 16)
        let copyLen = min(baseIV.count, 16)
        let src = [UInt8](baseIV)
        for i in 0..<copyLen {
            out[16 - copyLen + i] = src[src.count - copyLen + i]
        }
        var carry = UInt64(bitPattern: blockOffset)
        var idx = 15
        while idx >= 0 && carry != 0 {
            let sum = UInt64(out[idx]) + (carry & 0xFF)
            out[idx] = UInt8(sum & 0xFF)
            carry = (carry >> 8) + (sum >> 8)
            idx -= 1
        }
        return Data(out)
    }

    static func decrypt(_ data: Data, start: Int64, key: Data?, prepared: Prepared) throws -> Data {
        guard !data.isEmpty else { return data }
        var result = data
        let end = start + Int64(data.count)
        if start < Int64(prepared.header.count) {
            let headerEnd = Int(min(end, Int64(prepared.header.count)))
            let headerStart = Int(start)
            let len = headerEnd - headerStart
            if len > 0 {
                result.replaceSubrange(0..<len, with: prepared.header.subdata(in: headerStart..<headerEnd))
            }
        }
        guard let key else { return result }
        let samples = prepared.samples
        var low = 0
        var high = samples.count
        while low < high {
            let mid = (low + high) >> 1
            if samples[mid].end <= start { low = mid + 1 } else { high = mid }
        }
        for i in low..<samples.count {
            let sample = samples[i]
            if sample.start >= end { break }
            let begin = max(start, sample.start)
            let stop = min(end, sample.end)
            if begin >= stop { continue }
            let relative = begin - sample.start + sample.encryptedOffset
            let skip = Int(relative % 16)
            let iv = computeCtrIV(baseIV: sample.iv, blockOffset: relative / 16)
            let bufOffset = Int(begin - start)
            let chunkLen = Int(stop - begin)
            let plain = try CryptoPrimitives.aesCTRDecrypt(
                key: key,
                iv: iv,
                skipBytes: skip,
                data: result.subdata(in: bufOffset..<(bufOffset + chunkLen))
            )
            result.replaceSubrange(bufOffset..<(bufOffset + chunkLen), with: plain)
        }
        return result
    }
}
