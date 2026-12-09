// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Exact Swift port of Kotlin `Signer` (both v3 browsing signer and mobileV5 playback signer).
final class RequestSigner: @unchecked Sendable {
    struct SignedRequest: Sendable {
        let url: String
        let headers: [(String, String)]
        let body: Data?

        func headerValue(_ name: String) -> String? {
            headers.last(where: { $0.0.caseInsensitiveCompare(name) == .orderedSame })?.1
        }
    }

    private let clock: () -> Int64
    private let device: [(String, String)]
    private let random: () -> Double
    private let processNonce: String
    private let processStarted: Int64
    private let deviceToken: String
    private let mobileV5: Bool

    init(
        clock: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000.0) },
        device: [(String, String)] = VendorConstants.deviceOrdered,
        random: @escaping () -> Double = { Double.random(in: 0..<1) },
        processNonce: String? = nil,
        mobileV5: Bool = false
    ) {
        self.clock = clock
        self.device = device
        self.random = random
        let nonce: String
        if let provided = processNonce {
            nonce = provided
        } else {
            var bytes = [UInt8](repeating: 0, count: 18)
            for i in 0..<bytes.count { bytes[i] = UInt8.random(in: 0...255) }
            nonce = Data(bytes).base64EncodedString()
                .replacingOccurrences(of: "+", with: "-")
                .replacingOccurrences(of: "/", with: "_")
                .replacingOccurrences(of: "=", with: "")
        }
        self.processNonce = nonce
        self.processStarted = clock()
        if nonce.count == 25 && nonce.hasPrefix("A") {
            self.deviceToken = nonce
        } else {
            let padded = nonce + "AAAAAAAAAAAAAAAAAAAAAAAA"
            self.deviceToken = "A" + String(padded.prefix(24))
        }
        self.mobileV5 = mobileV5
    }

    private func rand32() -> UInt32 {
        UInt32(truncatingIfNeeded: Int64(random() * 4294967296.0))
    }

    private func varint(_ value: UInt64) -> Data {
        var n = value
        var out = Data()
        while n > 127 {
            out.append(UInt8((n & 127) | 128))
            n >>= 7
        }
        out.append(UInt8(n))
        return out
    }

    private enum ProtoField {
        case sint(Int, Int64)
        case float(Int, Float)
        case string(Int, String)
        case bytes(Int, Data)
    }

    private func proto(_ fields: [ProtoField]) -> Data {
        var out = Data()
        for field in fields {
            switch field {
            case let .sint(tag, n):
                out.append(varint(UInt64(tag) << 3))
                let zz: UInt64 = n < 0
                    ? UInt64(bitPattern: (-n &* 2) &- 1)
                    : UInt64(bitPattern: n &* 2)
                out.append(varint(zz))
            case let .float(tag, f):
                out.append(varint((UInt64(tag) << 3) | 5))
                var bits = f.bitPattern.littleEndian
                withUnsafeBytes(of: &bits) { out.append(contentsOf: $0) }
            case let .string(tag, s):
                let bytes = Data(s.utf8)
                if !bytes.isEmpty {
                    out.append(varint((UInt64(tag) << 3) | 2))
                    out.append(varint(UInt64(bytes.count)))
                    out.append(bytes)
                }
            case let .bytes(tag, bytes):
                if !bytes.isEmpty {
                    out.append(varint((UInt64(tag) << 3) | 2))
                    out.append(varint(UInt64(bytes.count)))
                    out.append(bytes)
                }
            }
        }
        return out
    }

    private func getIv(_ initial: UInt32, _ data: Data) -> UInt32 {
        var value = initial
        let bytes = [UInt8](data)
        for i in 0..<bytes.count {
            let b = UInt32(bytes[i])
            if (i & 1) == 0 {
                value = (value >> 4) ^ value ^ (value << 6) ^ b
            } else {
                value = ~((value >> 7) ^ value ^ (b | (value << 12)))
            }
        }
        return value
    }

    private func iv(_ query: Data, _ body: Data, _ ts: Int32) -> UInt32 {
        getIv(getIv(getIv(0x20230928, query), body), CryptoPrimitives.le32(ts))
    }

    func branch(query: String, body: Data?, ts: Int32) -> Int {
        let qSm3 = CryptoPrimitives.sm3(Data(query.utf8))
        let bMd5 = body.map { CryptoPrimitives.md5($0) } ?? Data(count: 16)
        let n = Int(iv(qSm3, bMd5, ts) & 15)
        if mobileV5 { return n == 12 ? 0 : 1 }
        return n % 3
    }

    private func sumMd5(_ data: Data) -> UInt32 {
        var check: UInt32 = 0x20220420
        let bytes = [UInt8](data)
        for i in 0..<12 {
            let temp = (check >> ((i & 1) == 0 ? 3 : 5)) ^ check
            if (i & 1) == 0 {
                check = UInt32(bytes[i]) ^ (check << 7)
            } else {
                check = ~(UInt32(bytes[i]) | (check << 11))
            }
            check ^= temp
        }
        return (check | 4) ^ 0x1000000
    }

    func hashF13(query: Data, body: Data, ts: Int32) -> Data {
        let ivVal = iv(query, body, ts) & 15
        if mobileV5 {
            precondition(ivVal == 12, "Unsupported v5 hash branch")
        } else {
            precondition(ivVal % 3 == 0, "Unsupported v3 hash branch")
        }
        let index = Int(ivVal) / 3
        let ivV1: UInt32 = mobileV5
            ? 0x9d4a97c2
            : [0xc4a78580, 0xb3c0fd39, 0xc58c5686, 0xc9aa3ba7, 0xf5a7adf2, 0x963c2ed1][index]
        let count = ivV1 &+ UInt32(bitPattern: ts)
        let tt = VendorConstants.hashTable.map { CryptoPrimitives.ror32($0, Int((count &+ 1) & 255)) }
        let shift = Int((count &+ 2) & 7)
        let padBytes: [UInt8] = [0xfa, 0x45, 0x61, 0xd7].map { v in
            UInt8(truncatingIfNeeded: (v | (v << 8)) >> shift)
        }
        var data = Data(capacity: query.count + body.count + 16)
        data.append(query)
        data.append(body)
        data.append(CryptoPrimitives.le32(ts))
        data.append(contentsOf: padBytes)
        data.append(CryptoPrimitives.hexDecode("00000000000001a0"))

        var di = [UInt32]()
        di.reserveCapacity(data.count / 4 + 112)
        var offset = 0
        while offset < data.count {
            di.append(CryptoPrimitives.readU32BE(data, at: offset))
            offset += 4
        }
        for i in 0..<112 {
            let x = di[i + 1]
            let y = di[i + 14]
            let w = di[i]
                &+ di[i + 9]
                &+ (CryptoPrimitives.rol32(x, 14) ^ CryptoPrimitives.rol32(x, 25) ^ (x >> 3))
                &+ (CryptoPrimitives.rol32(y, 13) ^ CryptoPrimitives.rol32(y, 15) ^ (y >> 10))
            di.append(w)
        }

        let initialRaw: [UInt32] = [
            0x7aba4fc8, 0x67166507, 0x6403fa00, 0x340f512f,
            984304912, 3005047866, 2874125293, 2152413264,
        ]
        let initial = initialRaw.map { CryptoPrimitives.ror32($0, Int(count & 31)) }
        let chosen: [Int] = mobileV5
            ? [96, 1, 3, 4, 0, 6, 5, 2, 0, 7, 7]
            : [
                [101, 5, 7, 6, 3, 2, 1, 0, 5, 4, 3],
                [96, 0, 6, 7, 5, 3, 2, 1, 5, 4, 4],
                [96, 7, 6, 2, 1, 4, 0, 5, 4, 3, 5],
                [99, 3, 6, 2, 4, 5, 1, 0, 0, 7, 6],
                [96, 0, 5, 6, 7, 3, 1, 2, 5, 4, 4],
                [100, 2, 0, 3, 5, 4, 6, 7, 2, 1, 5],
            ][index]

        var d = initial
        for i in 0..<chosen[0] {
            let base = ivV1 &+ UInt32(i)
            let n1 = ((d[chosen[3]] ^ d[chosen[4]]) & d[chosen[1]]) ^ d[chosen[3]]
            let n2 = CryptoPrimitives.rol32(d[chosen[1]], 26)
                ^ CryptoPrimitives.rol32(d[chosen[1]], 21)
                ^ CryptoPrimitives.rol32(d[chosen[1]], 7)
            let n4 = di[Int(base & 127)] &+ n1 &+ n2 &+ tt[Int(base & 63)] &+ d[chosen[5]]
            let n5 = CryptoPrimitives.rol32(d[chosen[2]], 30)
                ^ CryptoPrimitives.rol32(d[chosen[2]], 19)
                ^ CryptoPrimitives.rol32(d[chosen[2]], 10)
            let n6 = (d[chosen[2]] & d[chosen[6]]) | ((d[chosen[2]] | d[chosen[6]]) & d[chosen[7]])
            let old = d[chosen[9]]
            let popped = d.remove(at: 7)
            d.insert(popped, at: 0)
            d[chosen[10]] = n5 &+ n6 &+ n4
            d[chosen[8]] = old &+ n4
        }

        var ret = Data(capacity: 32)
        for i in 0..<8 {
            ret.append(CryptoPrimitives.be32(d[i] &+ initial[i]))
        }
        let folded = CryptoPrimitives.xorBytes(ret.subdata(in: 0..<16), ret.subdata(in: 16..<32))
        let tail = sumMd5(folded) | (mobileV5 ? 0x20 : 0)
        var out = Data(capacity: 20)
        out.append(folded)
        out.append(CryptoPrimitives.le32(tail))
        return out
    }

    func gorgon(query: String, body: Data?, ts: Int32, random: Int) -> String {
        var input = Data(capacity: 20)
        input.append(CryptoPrimitives.md5(Data(query.utf8)).prefix(4))
        if let body {
            input.append(CryptoPrimitives.md5(body).prefix(4))
        } else {
            input.append(Data(count: 4))
        }
        input.append(Data(count: 4))
        input.append(CryptoPrimitives.le32(Int32(67503104)))
        input.append(CryptoPrimitives.be32(ts))

        let key = [0x4a, 0x40, 0x16, (random >> 8) & 255, 0x47, 0x6c, 1, random & 255]
        var s = Array(0..<256)
        var j = 0
        for i in 0..<256 {
            j = (j + s[i] + key[i % 8]) & 255
            s[i] = s[j]
        }
        j = 0
        let inBytes = [UInt8](input)
        var out = [UInt8](repeating: 0, count: inBytes.count)
        for n in 0..<inBytes.count {
            let i = n + 1
            j += s[i]
            let y = s[j & 255]
            s[i] = y
            out[n] = inBytes[n] ^ UInt8(s[(y + y) & 255])
        }
        for i in 0..<out.count {
            let v = out[i]
            let value = ((v << 4) | (v >> 4))
            let next = out[(i + 1) < out.count ? (i + 1) : 0]
            let reversed = CryptoPrimitives.reverseBits8(next ^ value)
            out[i] = ~(reversed ^ 20)
        }
        var full = CryptoPrimitives.hexDecode("8404")
        full.append(UInt8(truncatingIfNeeded: random))
        full.append(UInt8(truncatingIfNeeded: random >> 8))
        full.append(0x40)
        full.append(0x01)
        full.append(contentsOf: out)
        return CryptoPrimitives.hexEncode(full)
    }

    private func xmxor(_ data: Data, _ key: Data) -> Data {
        let src = [UInt8](data)
        let k = [UInt8](key)
        let n = src.count
        var encoded = [Int](repeating: 0, count: n)
        for i in 0..<n {
            let at = (i * 4) & 28
            let d0 = Int(k[at])
            let d1 = Int(k[at + 1])
            let v = Int(src[i])
            var d2 = (((v << 4) | (v >> 4)) & 255) + d0
            d2 = (~d2) ^ d1
            d2 = (((d2 & 255) << 3) | ((d2 & 255) >> 5)) & 255
            d2 = (d2 + d1) & 255
            d2 = (d2 ^ d0) & 255
            encoded[n - i - 1] = (~d2) & 255
        }
        let last = encoded[n - 1] ^ encoded[n - 2]
        let first = encoded[0]
        encoded[0] = ((~last) &+ first) & 255
        encoded[1] = ((encoded[0] ^ encoded[n - 1] ^ 254) + encoded[1]) & 255
        let rot1 = ((encoded[1] << 3) | (encoded[1] >> 5)) & 255
        encoded[2] = (encoded[2] &+ ((last &- first) ^ rot1 ^ 2)) & 255
        if n > 4 {
            for i in 0..<(n - 4) {
                let rot2 = ((encoded[i + 2] << 3) | (encoded[i + 2] >> 5)) & 255
                let temp = rot2 ^ encoded[i + 1] ^ (i + 3)
                encoded[i + 3] = ((~temp) &+ encoded[i + 3]) & 255
            }
        }
        encoded[n - 1] = encoded[n - 1] ^ encoded[n - 2]
        var tailSum = 0
        for i in 1..<n { tailSum &+= encoded[i] }
        encoded[0] = ((encoded[0] ^ encoded[1]) &+ tailSum) & 255
        return Data(encoded.map { UInt8(truncatingIfNeeded: $0) })
    }

    private func deviceProto(_ identity: [(String, String)]?) -> Data {
        let who = identity ?? device
        let did = orderedLookup(who, "device_id") ?? ""
        return proto([
            .sint(1, 1), .sint(2, 2), .string(3, "8662"), .string(4, did),
            .string(5, processNonce), .string(6, "!noperm!"),
            .sint(7, -888888), .sint(8, -888888), .sint(9, 3), .sint(10, -888888),
            .string(11, "!notset!"), .string(12, "Asia/Shanghai,8"), .string(13, "zh_CN"), .sint(14, 4),
            .float(16, 0), .float(17, 0), .float(18, 0), .float(19, 0), .float(20, 0), .float(21, 0),
            .string(22, "16"), .sint(23, 41), .sint(24, 36),
            .sint(25, processStarted), .sint(26, processStarted),
            .sint(27, processStarted), .sint(28, processStarted),
            .sint(29, -1), .string(30, "25053RT47C"), .string(31, "Redmi"),
            .string(32, "25053RT47C"), .string(33, "25053RT47C"),
            .string(34, "Xiaomi"), .string(35, "Redmi"), .string(36, "Redmi"), .sint(38, 31),
        ])
    }

    func medusa(url: String, body: Data?, ts: Int32, identity: [(String, String)]? = nil) -> String {
        if mobileV5 { return medusaV5(url: url, body: body, ts: ts, who: identity ?? device) }
        let who = identity ?? device
        let bodyMd5 = body.map { CryptoPrimitives.md5($0) } ?? Data(count: 16)
        let queryStr = url.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).count > 1
            ? String(url[url.index(after: url.firstIndex(of: "?")!)...])
            : ""
        let query = Data(queryStr.utf8)
        let querySm3 = CryptoPrimitives.sm3(query)
        let queryBodyTs = hashF13(query: querySm3, body: bodyMd5, ts: ts)
        let nested = proto([.sint(1, 111), .sint(2, 10), .sint(3, 694367), .sint(5, 586952199)])
        let messageRand = Int64(rand32())
        let envLaunch = Int64(Int(random() * 21.0) + 100)
        let envPid = Int64(Int(random() * 2000.0) + 10001)
        let version = orderedLookup(who, "version_name") ?? "7.1.3.32"
        let env = proto([
            .sint(1, envLaunch), .sint(2, 146331399), .sint(3, 146331396),
            .sint(5, 7), .string(6, "v04.06.04.03-bugfix"), .sint(7, envPid),
            .bytes(12, deviceProto(who)),
            .bytes(13, proto([.sint(1, clock() / 1000), .sint(2, -2), .sint(4, 200)])),
            .string(14, version),
        ])
        var qhIn = Data()
        qhIn.append(query); qhIn.append(bodyMd5); qhIn.append(Data("none".utf8))
        let queryHash = CryptoPrimitives.sm3(qhIn)
        let message = proto([
            .bytes(1, CryptoPrimitives.hexDecode("f7e85ffad7d7dc3bd62ac87057cf6118")),
            .sint(2, 3), .sint(3, messageRand), .string(4, "8662"),
            .string(5, orderedLookup(who, "device_id") ?? ""), .string(6, "1588093228"),
            .string(7, version), .string(8, "v04.06.04-ml-android"),
            .sint(9, 67503104), .bytes(10, CryptoPrimitives.hexDecode("4001000000000000")),
            .sint(12, Int64(ts)), .bytes(13, queryBodyTs), .bytes(14, querySm3.prefix(6)),
            .bytes(15, nested), .string(16, processNonce), .sint(17, Int64(ts)),
            .bytes(19, queryHash), .string(20, "none"), .sint(21, 312), .bytes(23, env),
            .string(24, #"{"cmr":16777216,"cmr2":16777216,"un_h":1879194040,"vpn":0,"kd":0,"fkd":3672518972,"pd":-1872573247,"dyn":"","do":0,"tk":true}"#),
        ])
        let r = rand32()
        let signKey = CryptoPrimitives.hexDecode("8ebdfa3806ecc5cee79423e6029ed82540bc2218bb7eaef71cb691f7aa8aa2f5")
        var hashIn = Data()
        hashIn.append(signKey); hashIn.append(CryptoPrimitives.le32(r)); hashIn.append(signKey)
        let hash = CryptoPrimitives.sm3(hashIn)
        let d1 = (r >> 16) & 255
        let seedWord = ~(((d1 << 11) | (r >> 24)) ^ (d1 >> 5) ^ d1)
        let seed = [UInt8](CryptoPrimitives.le32(seedWord))

        var payloadBuf = CryptoPrimitives.hexDecode("4001000000000000")
        payloadBuf.append(xmxor(message, hash))
        var transformed = [UInt8](payloadBuf.reversed())
        for i in 0..<transformed.count {
            transformed[i] ^= seed[(~i) & 3]
        }
        let check: UInt32 = ((UInt32(querySm3[0]) & 63) << 14) | 0x18000001 | ((UInt32(queryBodyTs[0]) & 63) << 8)
        var packed = Data()
        packed.append(0x35)
        packed.append(CryptoPrimitives.le32(rand32()))
        packed.append(CryptoPrimitives.le32(check))
        packed.append(contentsOf: transformed)
        packed.append(UInt8(truncatingIfNeeded: r >> 16))
        packed.append(UInt8(truncatingIfNeeded: r >> 24))

        let encrypted = AesV3(key: CryptoPrimitives.hexDecode("f1593376766ea98d34f31b057a9d5be4"), timestamp: ts)
            .encrypt(source: packed, iv: CryptoPrimitives.hexDecode("1fe109a4125283f418de9e051a969e12"))
        let versionBytes = CryptoPrimitives.hexDecode("03000000f7e85ffad7d7dc3bd62ac87057cf6118")
        var prefix = Data(capacity: 20)
        for i in stride(from: 0, to: 20, by: 4) {
            let word = CryptoPrimitives.readU32LE(versionBytes, at: i) ^ UInt32(bitPattern: ts)
            prefix.append(CryptoPrimitives.le32(word))
        }
        var out = Data()
        out.append(prefix)
        out.append(UInt8(truncatingIfNeeded: r))
        out.append(UInt8(truncatingIfNeeded: r >> 8))
        out.append(0x00)
        out.append(0x01)
        out.append(encrypted)
        return out.base64EncodedString()
    }

    private func medusaV5(url: String, body: Data?, ts: Int32, who: [(String, String)]) -> String {
        let queryStr = url.firstIndex(of: "?").map { String(url[url.index(after: $0)...]) } ?? ""
        let query = CryptoPrimitives.sm3(Data(queryStr.utf8))
        let bodyMd5 = body.map { CryptoPrimitives.md5($0) } ?? Data(count: 16)
        let f13 = hashF13(query: query, body: bodyMd5, ts: ts)
        let flags = Data(count: 8)
        let version = orderedLookup(who, "version_name") ?? "7.4.7.32"
        let brand = orderedLookup(who, "device_brand").flatMap { $0.isEmpty ? nil : $0 } ?? "HONOR"
        let type = orderedLookup(who, "device_type") ?? "25053RT47C"
        let osVer = orderedLookup(who, "os_version") ?? "16"
        let did = orderedLookup(who, "device_id") ?? ""
        let channel = orderedLookup(who, "channel") ?? "update_64"
        let envLaunch = Int64(Int(random() * 21.0) + 100)
        let envPid = Int64(Int(random() * 2000.0) + 10001)

        let deviceInfo = proto([
            .sint(1, 1), .sint(2, 2), .string(3, "8662"), .string(4, did),
            .string(5, deviceToken), .string(6, "!noperm!"),
            .sint(7, -888888), .sint(8, -888888), .sint(9, 3), .sint(10, -888888),
            .string(11, "!notset!"), .string(12, "Asia/Shanghai,8"), .string(13, "zh_CN"), .sint(14, 4),
            .float(16, 0), .float(17, 0), .float(18, 0), .float(19, 0), .float(20, 0), .float(21, 0),
            .string(22, osVer), .sint(23, 41), .sint(24, 36),
            .sint(25, processStarted), .sint(26, processStarted),
            .sint(27, processStarted), .sint(28, clock()),
            .sint(29, -1), .string(30, type), .string(31, brand), .string(32, type), .string(33, type),
            .string(34, brand), .string(35, brand), .string(36, brand), .sint(38, 31),
        ])
        let env = proto([
            .sint(1, envLaunch), .sint(2, 247235599), .sint(3, 247235596),
            .sint(5, 7), .string(6, "v04.10.03.04-bugfix"), .sint(7, envPid),
            .string(8, channel), .bytes(12, deviceInfo),
            .bytes(13, proto([.sint(1, Int64(ts)), .sint(2, -2), .sint(4, 200)])),
            .string(14, version),
        ])
        let message = proto([
            .bytes(1, V5Constants.magic), .sint(2, 5), .sint(3, Int64(rand32())),
            .string(4, "8662"), .string(5, did), .string(6, V5Constants.license),
            .string(7, version), .string(8, "v04.10.03-ml-android"), .sint(9, 0x040a0300),
            .bytes(10, flags), .sint(12, Int64(ts)), .bytes(13, f13), .bytes(14, query.prefix(6)),
            .bytes(15, proto([.sint(1, 305), .sint(2, 4), .sint(3, 694367), .sint(5, 1621072674)])),
            .string(16, deviceToken), .sint(17, Int64(ts)), .string(20, "none"),
            .sint(21, V5Constants.field21), .bytes(23, env),
            .string(24, #"{"cmr":16777216,"cmr2":16777216,"un_h":11,"vpn":0,"kd":0,"dyn":"","do":1,"tk":true}"#),
        ])

        let nonce = rand32()
        let key = V5Constants.signKey
        var hashIn = Data()
        hashIn.append(key); hashIn.append(CryptoPrimitives.le32(nonce)); hashIn.append(key)
        let hash = CryptoPrimitives.sm3(hashIn)
        let high = (nonce >> 16) & 255
        let seedWord = ~(((high << 11) | (nonce >> 24)) ^ (high >> 5) ^ high)
        let seed = [UInt8](CryptoPrimitives.le32(seedWord))

        var payloadBuf = Data(flags)
        payloadBuf.append(xmxor(message, hash))
        var transformed = [UInt8](payloadBuf.reversed())
        for i in 0..<transformed.count {
            transformed[i] ^= seed[(~i) & 3]
        }
        let check: UInt32 = 0x18000001 | ((UInt32(query[0]) & 63) << 14) | ((UInt32(f13[0]) & 63) << 8)
        var packed = Data()
        packed.append(0xca)
        packed.append(CryptoPrimitives.le32(rand32()))
        packed.append(CryptoPrimitives.le32(check))
        packed.append(contentsOf: transformed)
        packed.append(UInt8(truncatingIfNeeded: nonce >> 16))
        packed.append(UInt8(truncatingIfNeeded: nonce >> 24))

        let encrypted = AesV3(key: CryptoPrimitives.md5(key.subdata(in: 0..<16)), timestamp: ts, v5: true)
            .encrypt(source: packed, iv: CryptoPrimitives.md5(key.subdata(in: 16..<32)))

        var prefixBytes = [UInt8](CryptoPrimitives.le32(UInt32(5)) + V5Constants.magic)
        let tsLE = [UInt8](CryptoPrimitives.le32(ts))
        for i in 0..<prefixBytes.count {
            prefixBytes[i] ^= tsLE[i & 3]
        }
        var out = Data(prefixBytes)
        out.append(UInt8(truncatingIfNeeded: nonce))
        out.append(UInt8(truncatingIfNeeded: nonce >> 8))
        out.append(0x00)
        out.append(0x01)
        out.append(encrypted)
        return out.base64EncodedString()
    }

    func helios(ts: Int32) -> String {
        let random = rand32()
        var md5In = CryptoPrimitives.le32(random)
        md5In.append(Data("8662".utf8))
        let ascii = Data(CryptoPrimitives.hexEncode(CryptoPrimitives.md5(md5In)).utf8)
        var words: [UInt64] = (0..<4).map { CryptoPrimitives.readU64LE(ascii, at: $0 * 8) }
        var table: [UInt64] = [words[0]]
        var b0 = words.removeFirst()
        var b8 = words.removeFirst()
        for i in 0..<34 {
            var x8 = (CryptoPrimitives.ror64(b8, 8) &+ b0) ^ UInt64(i)
            words.append(x8)
            x8 ^= CryptoPrimitives.ror64(b0, 61)
            table.append(x8)
            b0 = x8
            b8 = words.removeFirst()
        }
        let license = mobileV5 ? V5Constants.license : "1588093228"
        let text = Data("\(ts)-\(license)-8662".utf8)
        let padding = 16 - (text.count % 16)
        var data = text
        data.append(contentsOf: [UInt8](repeating: UInt8(padding), count: padding))

        var output = CryptoPrimitives.le32(random)
        var at = 0
        while at < data.count {
            var a = CryptoPrimitives.readU64LE(data, at: at)
            var b = CryptoPrimitives.readU64LE(data, at: at + 8)
            for i in 0..<34 {
                b = table[i] ^ (a &+ CryptoPrimitives.ror64(b, 8))
                a = b ^ CryptoPrimitives.ror64(a, 61)
            }
            output.append(CryptoPrimitives.le64(a))
            output.append(CryptoPrimitives.le64(b))
            at += 16
        }
        return output.base64EncodedString()
    }

    func sign(
        base: String,
        values: [(String, String)],
        body: Data? = nil,
        identity: [(String, String)]? = nil
    ) throws -> SignedRequest {
        let now = clock()
        let ts = Int32(truncatingIfNeeded: now / 1000)
        for offset: Int64 in 0...127 {
            let ticket = now + offset
            let merged = mergedOrdered(values, [("ts", String(ts)), ("_rticket", String(ticket))])
            let query = Self.encodeQuery(merged)
            if branch(query: query, body: body, ts: ts) == 0 {
                let url = "\(base)?\(query)"
                let rand = Int(random() * 65536.0)
                var headers: [(String, String)] = [
                    ("User-Agent", body != nil ? VendorConstants.videoUA : VendorConstants.appUA),
                    ("Accept", "application/json; charset=utf-8,application/x-protobuf"),
                    ("x-ss-req-ticket", String(ticket)),
                    ("x-tt-request-tag", "t=0;n=0"),
                    ("passport-sdk-version", "50561"),
                    ("sdk-version", "2"),
                    ("x-xs-from-web", "0"),
                    ("x-khronos", String(ts)),
                    ("x-ladon", CryptoPrimitives.be32(ts).base64EncodedString()),
                    ("x-argus", CryptoPrimitives.le32(ts).base64EncodedString()),
                    ("x-gorgon", gorgon(query: query, body: body, ts: ts, random: rand)),
                    ("x-helios", helios(ts: ts)),
                    ("x-medusa", medusa(url: url, body: body, ts: ts, identity: identity)),
                    ("x-tt-dt", ""),
                ]
                if let body {
                    headers.append(("Content-Type", "application/json; charset=UTF-8"))
                    headers.append(("x-vc-bdturing-sdk-version", "3.7.2.cn"))
                    headers.append(("x-ss-stub", CryptoPrimitives.hexEncode(CryptoPrimitives.md5(body), uppercase: true)))
                }
                return SignedRequest(url: url, headers: headers, body: body)
            }
        }
        throw NSError(domain: "MowanSigner", code: -1, userInfo: [NSLocalizedDescriptionKey: "无法生成请求签名"])
    }

    func signPlayback(
        base: String,
        values: [(String, String)],
        body: Data? = nil,
        now: Int64? = nil
    ) throws -> SignedRequest {
        let nowMs = now ?? clock()
        let ts = Int32(truncatingIfNeeded: nowMs / 1000)
        for offset: Int64 in 0...1023 {
            let ticket = nowMs + offset
            let merged = mergedOrdered(values, [("_rticket", String(ticket))])
            let query = Self.encodeQuery(merged)
            if branch(query: query, body: body, ts: ts) != 0 { continue }
            let url = "\(base)?\(query)"
            var headers: [(String, String)] = [
                ("User-Agent", VendorConstants.playerUA),
                ("Accept", "application/json; charset=utf-8,application/x-protobuf"),
                ("x-ss-req-ticket", String(ticket)),
                ("sdk-version", "2"),
                ("x-xs-from-web", "0"),
                ("x-khronos", String(ts)),
                ("x-ladon", CryptoPrimitives.be32(ts).base64EncodedString()),
                ("x-argus", CryptoPrimitives.le32(ts).base64EncodedString()),
                ("x-gorgon", gorgon(query: query, body: body, ts: ts, random: Int(random() * 65536.0))),
                ("x-helios", helios(ts: ts)),
                ("x-medusa", medusa(url: url, body: body, ts: ts, identity: mobileV5 ? merged : nil)),
            ]
            if mobileV5 {
                let keep: Set<String> = ["x-khronos", "x-helios", "x-medusa"]
                headers.removeAll { !keep.contains($0.0) }
            }
            if let body {
                headers.append(("Content-Type", "application/json; charset=utf-8"))
                headers.append(("x-ss-stub", CryptoPrimitives.hexEncode(CryptoPrimitives.md5(body), uppercase: true)))
            }
            return SignedRequest(url: url, headers: headers, body: body)
        }
        throw NSError(domain: "MowanSigner", code: -2, userInfo: [NSLocalizedDescriptionKey: "无法生成播放签名"])
    }

    static func encodeQuery(_ pairs: [(String, String)]) -> String {
        pairs.map { "\(encodeComponent($0.0))=\(encodeComponent($0.1))" }.joined(separator: "&")
    }

    /// Exact match for Kotlin's `URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("%7E", "~")`.
    static func encodeComponent(_ value: String) -> String {
        let hex: [UInt8] = Array("0123456789ABCDEF".utf8)
        var out = [UInt8]()
        out.reserveCapacity(value.utf8.count)
        for b in value.utf8 {
            let isUnreserved =
                (b >= 48 && b <= 57) ||     // 0-9
                (b >= 65 && b <= 90) ||     // A-Z
                (b >= 97 && b <= 122) ||    // a-z
                b == 45 || b == 95 || b == 46 || b == 42 || b == 126 // - _ . * ~
            if isUnreserved {
                out.append(b)
            } else {
                out.append(37) // '%'
                out.append(hex[Int(b >> 4)])
                out.append(hex[Int(b & 0x0F)])
            }
        }
        return String(bytes: out, encoding: .ascii) ?? ""
    }
}
