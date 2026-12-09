// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Exact Swift port of `CommentSignature.kt` for anonymous read-only episode comments.
struct CommentSigner {
    private func pad16(_ data: Data) -> Data {
        let p = 16 - (data.count % 16)
        var out = data
        out.append(contentsOf: [UInt8](repeating: UInt8(p), count: p))
        return out
    }

    private enum Field {
        case varint(Int, UInt64)
        case bytes(Int, Data)
        case string(Int, String)
    }

    private func encodeProto(_ fields: [Field]) -> Data {
        var out = Data()
        func writeVar(_ value: UInt64) {
            var n = value
            while (n >> 7) != 0 {
                out.append(UInt8((n & 127) | 128))
                n >>= 7
            }
            out.append(UInt8(n))
        }
        for field in fields {
            switch field {
            case let .varint(tag, v):
                writeVar(UInt64(tag << 3))
                writeVar(v)
            case let .bytes(tag, d):
                writeVar(UInt64((tag << 3) | 2))
                writeVar(UInt64(d.count))
                out.append(d)
            case let .string(tag, s):
                let d = Data(s.utf8)
                writeVar(UInt64((tag << 3) | 2))
                writeVar(UInt64(d.count))
                out.append(d)
            }
        }
        return out
    }

    func headers(query: String, now: Int64 = Int64(Date().timeIntervalSince1970 * 1000.0), nonce: Data? = nil) throws -> [String: String] {
        let nBytes: [UInt8]
        if let provided = nonce {
            precondition(provided.count == 11)
            nBytes = [UInt8](provided)
        } else {
            nBytes = (0..<11).map { _ in UInt8.random(in: 0...255) }
        }
        let ts = now / 1000
        let first = UInt8(((Int(nBytes[0]) % 7) + 1) << 5)
        let second = UInt8(0xe0 | (nBytes[1] & 15))

        var input = Data(capacity: 20)
        input.append(CryptoPrimitives.md5(Data(query.utf8)).prefix(4))
        input.append(Data(count: 8))
        input.append(CryptoPrimitives.hexDecode("00010704"))
        input.append(CryptoPrimitives.be32(Int32(truncatingIfNeeded: ts)))

        let key = [0x4a, 0, 0x16, Int(second), 0x47, 0x6c, 0, Int(first)]
        var box = Array(0..<256)
        var j = 0
        for i in 0..<256 {
            j = (j + box[i] + key[i % 8]) & 255
            box[i] = box[j]
        }
        j = 0
        var arr = [UInt8](input)
        for n in 0..<arr.count {
            let i = n + 1
            j = (j + box[i]) & 255
            box[i] = box[j]
            arr[n] ^= UInt8(box[(box[i] + box[j]) & 255])
        }
        for i in 0..<arr.count {
            let v = arr[i]
            let swapped = (v << 4) | (v >> 4)
            let next = arr[(i + 1) % arr.count]
            arr[i] = CryptoPrimitives.reverseBits8(swapped ^ next) ^ 0xeb
        }
        var gorgonBytes = Data([0x84, 0x04, first, second, 0x00, 0x00])
        gorgonBytes.append(contentsOf: arr)

        return [
            "X-Gorgon": CryptoPrimitives.hexEncode(gorgonBytes),
            "X-Khronos": String(ts),
            "X-SS-Req-Ticket": String(now),
            "X-SS-STUB": "",
            "X-Argus": try argus(query: query, ts: ts, nonce: nBytes),
            "X-Ladon": ladon(ts: ts, salt: Data(nBytes[2..<6])),
        ]
    }

    private func ladon(ts: Int64, salt: Data) -> String {
        var md5In = salt
        md5In.append(Data("8662".utf8))
        let ascii = Data(CryptoPrimitives.hexEncode(CryptoPrimitives.md5(md5In)).utf8)
        var queue: [UInt64] = [
            CryptoPrimitives.readU64LE(ascii, at: 16),
            CryptoPrimitives.readU64LE(ascii, at: 24),
        ]
        var left = CryptoPrimitives.readU64LE(ascii, at: 0)
        var right = CryptoPrimitives.readU64LE(ascii, at: 8)
        var keys = [UInt64](repeating: 0, count: 34)
        for i in 0..<34 {
            keys[i] = left
            let next = (CryptoPrimitives.ror64(right, 8) &+ left) ^ UInt64(i)
            queue.append(next)
            left = next ^ CryptoPrimitives.rol64(left, 3)
            right = queue.removeFirst()
        }
        let data = pad16(Data("\(ts)-1611921764-3019".utf8))
        var result = salt
        var at = 0
        while at < data.count {
            var a = CryptoPrimitives.readU64LE(data, at: at)
            var b = CryptoPrimitives.readU64LE(data, at: at + 8)
            for k in keys {
                b = k ^ (a &+ CryptoPrimitives.ror64(b, 8))
                a = b ^ CryptoPrimitives.rol64(a, 3)
            }
            result.append(CryptoPrimitives.le64(a))
            result.append(CryptoPrimitives.le64(b))
            at += 16
        }
        return result.base64EncodedString()
    }

    private func argus(query: String, ts: Int64, nonce: [UInt8]) throws -> String {
        let random = UInt64(CryptoPrimitives.readU32LE(Data(nonce), at: 6))
        let nested = encodeProto([
            .varint(1, UInt64(2 + (Int(nonce[10]) % 49) * 2)),
            .varint(2, 1388734),
            .varint(3, 1388734),
            .varint(4, 1388734),
        ])
        let message = encodeProto([
            .varint(1, 0x40401252),
            .varint(2, 2),
            .varint(3, random),
            .string(4, "3019"),
            .string(6, "1611921764"),
            .string(7, "6.8.1.32"),
            .string(8, "v04.07.01-ml-android"),
            .varint(9, 135135744),
            .bytes(10, Data(count: 8)),
            .varint(12, UInt64(ts * 2)),
            .bytes(13, CryptoPrimitives.sm3(Data(count: 16)).prefix(6)),
            .bytes(14, CryptoPrimitives.sm3(Data(query.utf8)).prefix(6)),
            .bytes(15, nested),
            .string(20, "none"),
            .varint(21, 738),
        ])

        let secret = CryptoPrimitives.hexDecode("ac1adaae95a7af94a5114ab3b3a97dd80050aa0a39314c40528caec95256c28c")
        var sm3In = secret
        sm3In.append(CryptoPrimitives.hexDecode("3ccc567b"))
        sm3In.append(secret)
        let derived = CryptoPrimitives.sm3(sm3In)

        var keys = [UInt64](repeating: 0, count: 72)
        for i in 0..<4 { keys[i] = CryptoPrimitives.readU64LE(derived, at: i * 8) }
        for i in 4..<72 {
            let x = CryptoPrimitives.ror64(keys[i - 1], 3) ^ keys[i - 3]
            let zBit = (UInt64(0x3dc94c3a046d678b) >> UInt64((i - 4) % 62)) & 1
            keys[i] = (~keys[i - 4]) ^ x ^ CryptoPrimitives.ror64(x, 1) ^ zBit ^ 3
        }

        let blocks = pad16(message)
        var encrypted = Data(capacity: blocks.count)
        var at = 0
        while at < blocks.count {
            var a = CryptoPrimitives.readU64LE(blocks, at: at)
            var b = CryptoPrimitives.readU64LE(blocks, at: at + 8)
            for k in keys {
                let next = a
                    ^ (CryptoPrimitives.rol64(b, 1) & CryptoPrimitives.rol64(b, 8))
                    ^ CryptoPrimitives.rol64(b, 2)
                    ^ k
                a = b
                b = next
            }
            encrypted.append(CryptoPrimitives.le64(a))
            encrypted.append(CryptoPrimitives.le64(b))
            at += 16
        }

        let mask = [UInt8](CryptoPrimitives.hexDecode("d04ffdffd04ffdff"))
        let encArr = [UInt8](encrypted)
        var scrambled = [UInt8](repeating: 0, count: encArr.count)
        for i in 0..<encArr.count {
            scrambled[i] = encArr[i] ^ mask[i % 8]
        }
        var combined = Data(mask)
        combined.append(contentsOf: scrambled)
        var container = CryptoPrimitives.hexDecode("a6e783ee7001100918")
        container.append(contentsOf: combined.reversed())
        container.append(CryptoPrimitives.hexDecode("567b"))

        let aesKey = CryptoPrimitives.md5(secret.subdata(in: 0..<16))
        let aesIV = CryptoPrimitives.md5(secret.subdata(in: 16..<32))
        let ciphered = try CryptoPrimitives.aesCBCCrypt(
            encrypt: true,
            pkcs7Padding: true,
            key: aesKey,
            iv: aesIV,
            data: container
        )
        var out = CryptoPrimitives.hexDecode("3ccc")
        out.append(ciphered)
        return out.base64EncodedString()
    }
}
