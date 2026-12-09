// SPDX-License-Identifier: GPL-3.0-only
import CommonCrypto
import CryptoKit
import Foundation
import zlib

enum CryptoPrimitives {
    // MARK: - Hex & Base64

    static func hexDecode(_ value: String) -> Data {
        let chars = Array(value.utf8)
        precondition(chars.count % 2 == 0, "Hex string must have even length")
        var out = Data(capacity: chars.count / 2)
        var i = 0
        while i < chars.count {
            let hi = hexNibble(chars[i])
            let lo = hexNibble(chars[i + 1])
            out.append((hi << 4) | lo)
            i += 2
        }
        return out
    }

    private static func hexNibble(_ c: UInt8) -> UInt8 {
        switch c {
        case 48...57: return c - 48
        case 65...70: return c - 55
        case 97...102: return c - 87
        default: return 0
        }
    }

    static func hexEncode(_ data: Data, uppercase: Bool = false) -> String {
        let alphabet: [UInt8] = uppercase
            ? Array("0123456789ABCDEF".utf8)
            : Array("0123456789abcdef".utf8)
        var chars = [UInt8](repeating: 0, count: data.count * 2)
        for (i, b) in data.enumerated() {
            chars[i * 2] = alphabet[Int(b >> 4)]
            chars[i * 2 + 1] = alphabet[Int(b & 0x0F)]
        }
        return String(bytes: chars, encoding: .ascii) ?? ""
    }

    static func decodeBase64Lenient(_ input: String) -> Data? {
        var s = input
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "\r", with: "")
            .replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        guard s.count % 4 != 1 else { return nil }
        let rem = s.count % 4
        if rem != 0 {
            s += String(repeating: "=", count: 4 - rem)
        }
        return Data(base64Encoded: s)
    }

    // MARK: - Endian & Bit Helpers

    static func le32(_ value: Int32) -> Data {
        var v = UInt32(bitPattern: value).littleEndian
        return withUnsafeBytes(of: &v) { Data($0) }
    }

    static func le32(_ value: UInt32) -> Data {
        var v = value.littleEndian
        return withUnsafeBytes(of: &v) { Data($0) }
    }

    static func be32(_ value: Int32) -> Data {
        var v = UInt32(bitPattern: value).bigEndian
        return withUnsafeBytes(of: &v) { Data($0) }
    }

    static func be32(_ value: UInt32) -> Data {
        var v = value.bigEndian
        return withUnsafeBytes(of: &v) { Data($0) }
    }

    static func le64(_ value: Int64) -> Data {
        var v = UInt64(bitPattern: value).littleEndian
        return withUnsafeBytes(of: &v) { Data($0) }
    }

    static func le64(_ value: UInt64) -> Data {
        var v = value.littleEndian
        return withUnsafeBytes(of: &v) { Data($0) }
    }

    static func readU32BE(_ data: Data, at offset: Int) -> UInt32 {
        let base = data.startIndex + offset
        return (UInt32(data[base]) << 24)
            | (UInt32(data[base + 1]) << 16)
            | (UInt32(data[base + 2]) << 8)
            | UInt32(data[base + 3])
    }

    static func readI32BE(_ data: Data, at offset: Int) -> Int32 {
        Int32(bitPattern: readU32BE(data, at: offset))
    }

    static func readU32LE(_ data: Data, at offset: Int) -> UInt32 {
        let base = data.startIndex + offset
        return UInt32(data[base])
            | (UInt32(data[base + 1]) << 8)
            | (UInt32(data[base + 2]) << 16)
            | (UInt32(data[base + 3]) << 24)
    }

    static func readI32LE(_ data: Data, at offset: Int) -> Int32 {
        Int32(bitPattern: readU32LE(data, at: offset))
    }

    static func readI64BE(_ data: Data, at offset: Int) -> Int64 {
        let hi = UInt64(readU32BE(data, at: offset))
        let lo = UInt64(readU32BE(data, at: offset + 4))
        return Int64(bitPattern: (hi << 32) | lo)
    }

    static func readU64LE(_ data: Data, at offset: Int) -> UInt64 {
        let lo = UInt64(readU32LE(data, at: offset))
        let hi = UInt64(readU32LE(data, at: offset + 4))
        return (hi << 32) | lo
    }

    static func readI64LE(_ data: Data, at offset: Int) -> Int64 {
        Int64(bitPattern: readU64LE(data, at: offset))
    }

    @inline(__always)
    static func rol32(_ v: UInt32, _ n: Int) -> UInt32 {
        let s = UInt32(n & 31)
        return s == 0 ? v : ((v << s) | (v >> (32 - s)))
    }

    @inline(__always)
    static func ror32(_ v: UInt32, _ n: Int) -> UInt32 {
        let s = UInt32(n & 31)
        return s == 0 ? v : ((v >> s) | (v << (32 - s)))
    }

    @inline(__always)
    static func rol64(_ v: UInt64, _ n: Int) -> UInt64 {
        let s = UInt64(n & 63)
        return s == 0 ? v : ((v << s) | (v >> (64 - s)))
    }

    @inline(__always)
    static func ror64(_ v: UInt64, _ n: Int) -> UInt64 {
        let s = UInt64(n & 63)
        return s == 0 ? v : ((v >> s) | (v << (64 - s)))
    }

    @inline(__always)
    static func reverseBits8(_ value: UInt8) -> UInt8 {
        var b = value
        b = ((b & 0xF0) >> 4) | ((b & 0x0F) << 4)
        b = ((b & 0xCC) >> 2) | ((b & 0x33) << 2)
        b = ((b & 0xAA) >> 1) | ((b & 0x55) << 1)
        return b
    }

    static func xorBytes(_ a: Data, _ b: Data) -> Data {
        guard !b.isEmpty else { return a }
        var out = Data(count: a.count)
        let aBytes = [UInt8](a)
        let bBytes = [UInt8](b)
        for i in 0..<aBytes.count {
            out[i] = aBytes[i] ^ bBytes[i % bBytes.count]
        }
        return out
    }

    // MARK: - Digests (MD5, SHA-512, SM3)

    static func md5(_ data: Data) -> Data {
        Data(Insecure.MD5.hash(data: data))
    }

    static func sha512(_ data: Data) -> Data {
        Data(SHA512.hash(data: data))
    }

    /// Standard GB/T 32905 SM3 cryptographic hash (256-bit).
    static func sm3(_ data: Data) -> Data {
        var iv: [UInt32] = [
            0x7380166F, 0x4914B2B9, 0x172442D7, 0xDA8A0600,
            0xA96F30BC, 0x163138AA, 0xE38DEE4D, 0xB0FB0E4E,
        ]
        var msg = [UInt8](data)
        let bitLen = UInt64(msg.count) * 8
        msg.append(0x80)
        while (msg.count % 64) != 56 {
            msg.append(0x00)
        }
        var bigLen = bitLen.bigEndian
        withUnsafeBytes(of: &bigLen) { msg.append(contentsOf: $0) }

        var w = [UInt32](repeating: 0, count: 68)
        var w1 = [UInt32](repeating: 0, count: 64)

        var offset = 0
        while offset < msg.count {
            for i in 0..<16 {
                let p = offset + i * 4
                w[i] = (UInt32(msg[p]) << 24)
                    | (UInt32(msg[p + 1]) << 16)
                    | (UInt32(msg[p + 2]) << 8)
                    | UInt32(msg[p + 3])
            }
            for j in 16..<68 {
                let x = w[j - 16] ^ w[j - 9] ^ rol32(w[j - 3], 15)
                let p1 = x ^ rol32(x, 15) ^ rol32(x, 23)
                w[j] = p1 ^ rol32(w[j - 13], 7) ^ w[j - 6]
            }
            for j in 0..<64 {
                w1[j] = w[j] ^ w[j + 4]
            }

            var a = iv[0], b = iv[1], c = iv[2], d = iv[3]
            var e = iv[4], f = iv[5], g = iv[6], h = iv[7]

            for j in 0..<64 {
                let tj: UInt32 = j < 16 ? 0x79CC4519 : 0x7A879D8A
                let ss1 = rol32(rol32(a, 12) &+ e &+ rol32(tj, j), 7)
                let ss2 = ss1 ^ rol32(a, 12)
                let ff: UInt32 = j < 16 ? (a ^ b ^ c) : ((a & b) | (a & c) | (b & c))
                let gg: UInt32 = j < 16 ? (e ^ f ^ g) : ((e & f) | ((~e) & g))
                let tt1 = ff &+ d &+ ss2 &+ w1[j]
                let tt2 = gg &+ h &+ ss1 &+ w[j]
                d = c
                c = rol32(b, 9)
                b = a
                a = tt1
                h = g
                g = rol32(f, 19)
                f = e
                e = tt2 ^ rol32(tt2, 9) ^ rol32(tt2, 17)
            }

            iv[0] ^= a; iv[1] ^= b; iv[2] ^= c; iv[3] ^= d
            iv[4] ^= e; iv[5] ^= f; iv[6] ^= g; iv[7] ^= h
            offset += 64
        }

        var digest = Data(capacity: 32)
        for word in iv {
            var be = word.bigEndian
            withUnsafeBytes(of: &be) { digest.append(contentsOf: $0) }
        }
        return digest
    }

    // MARK: - AES-CBC & AES-CTR (CommonCrypto)

    static func aesCBCCrypt(
        encrypt: Bool,
        pkcs7Padding: Bool,
        key: Data,
        iv: Data,
        data: Data
    ) throws -> Data {
        let operation = CCOperation(encrypt ? kCCEncrypt : kCCDecrypt)
        let options = CCOptions(pkcs7Padding ? kCCOptionPKCS7Padding : 0)
        var outBytes = [UInt8](repeating: 0, count: data.count + kCCBlockSizeAES128)
        var numBytes = 0
        let status = key.withUnsafeBytes { keyPtr in
            iv.withUnsafeBytes { ivPtr in
                data.withUnsafeBytes { dataPtr in
                    CCCrypt(
                        operation,
                        CCAlgorithm(kCCAlgorithmAES),
                        options,
                        keyPtr.baseAddress, key.count,
                        ivPtr.baseAddress,
                        dataPtr.baseAddress, data.count,
                        &outBytes, outBytes.count,
                        &numBytes
                    )
                }
            }
        }
        guard status == kCCSuccess else {
            throw NSError(domain: "MowanCrypto", code: Int(status), userInfo: [NSLocalizedDescriptionKey: "AES-CBC 失败"])
        }
        return Data(outBytes.prefix(numBytes))
    }

    /// AES-128-CTR (big-endian counter, identical to Java AES/CTR/NoPadding) with optional initial skip bytes.
    static func aesCTRDecrypt(key: Data, iv: Data, skipBytes: Int, data: Data) throws -> Data {
        var cryptor: CCCryptorRef?
        let status = key.withUnsafeBytes { keyPtr in
            iv.withUnsafeBytes { ivPtr in
                CCCryptorCreateWithMode(
                    CCOperation(kCCDecrypt),
                    CCMode(kCCModeCTR),
                    CCAlgorithm(kCCAlgorithmAES),
                    CCPadding(ccNoPadding),
                    ivPtr.baseAddress,
                    keyPtr.baseAddress,
                    key.count,
                    nil, 0, 0,
                    CCModeOptions(kCCModeOptionCTR_BE),
                    &cryptor
                )
            }
        }
        guard status == kCCSuccess, let ref = cryptor else {
            throw NSError(domain: "MowanCrypto", code: Int(status), userInfo: [NSLocalizedDescriptionKey: "AES-CTR 初始化失败"])
        }
        defer { CCCryptorRelease(ref) }

        if skipBytes > 0 {
            let zeros = [UInt8](repeating: 0, count: skipBytes)
            var discard = [UInt8](repeating: 0, count: skipBytes)
            var moved = 0
            let s = CCCryptorUpdate(ref, zeros, skipBytes, &discard, skipBytes, &moved)
            guard s == kCCSuccess else {
                throw NSError(domain: "MowanCrypto", code: Int(s), userInfo: [NSLocalizedDescriptionKey: "AES-CTR 偏移失败"])
            }
        }

        var out = [UInt8](repeating: 0, count: data.count)
        var moved = 0
        let updateStatus = data.withUnsafeBytes { ptr in
            CCCryptorUpdate(ref, ptr.baseAddress, data.count, &out, out.count, &moved)
        }
        guard updateStatus == kCCSuccess else {
            throw NSError(domain: "MowanCrypto", code: Int(updateStatus), userInfo: [NSLocalizedDescriptionKey: "AES-CTR 解密失败"])
        }
        return Data(out.prefix(moved))
    }

    // MARK: - GZIP Compression (zlib RFC 1952)

    static func gzipCompress(_ data: Data) -> Data {
        var stream = z_stream()
        let initStatus = deflateInit2_(
            &stream,
            Z_DEFAULT_COMPRESSION,
            Z_DEFLATED,
            MAX_WBITS + 16,
            8,
            Z_DEFAULT_STRATEGY,
            ZLIB_VERSION,
            Int32(MemoryLayout<z_stream>.size)
        )
        guard initStatus == Z_OK else { return Data() }
        defer { deflateEnd(&stream) }

        var output = Data(capacity: max(64, data.count / 2 + 32))
        let chunkSize = 16_384
        var buffer = [UInt8](repeating: 0, count: chunkSize)

        data.withUnsafeBytes { rawBuf in
            stream.next_in = UnsafeMutablePointer(mutating: rawBuf.bindMemory(to: Bytef.self).baseAddress)
            stream.avail_in = uInt(data.count)
            var status: Int32 = Z_OK
            repeat {
                buffer.withUnsafeMutableBytes { outBuf in
                    stream.next_out = outBuf.bindMemory(to: Bytef.self).baseAddress
                    stream.avail_out = uInt(chunkSize)
                    status = deflate(&stream, Z_FINISH)
                }
                let produced = chunkSize - Int(stream.avail_out)
                if produced > 0 {
                    output.append(buffer, count: produced)
                }
            } while status == Z_OK
        }
        return output
    }
}
