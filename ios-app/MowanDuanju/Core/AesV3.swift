// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Exact Swift port of AesV3 (protocol-specific carrier cipher for v3 and v5).
struct AesV3 {
    private let v5: Bool
    private let box: [Int]
    private let con: [Int]
    private let order: [Int]
    private let keys: [[Int]]

    init(key: Data, timestamp: Int32, v5: Bool = false) {
        self.v5 = v5
        let word = Int(timestamp & 3)
        let srcBox = v5 ? V5Constants.sbox : VendorConstants.sbox
        self.box = (0..<256).map { Int(srcBox[word * 256 + $0]) }
        self.con = v5
            ? [[2, 0, 3, 1], [1, 3, 2, 0], [3, 2, 1, 0], [2, 3, 1, 0]][word]
            : [[1, 0, 2, 3], [2, 0, 3, 1], [0, 1, 3, 2], [1, 0, 2, 3]][word]
        self.order = v5
            ? [
                [0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11],
                [0, 9, 14, 11, 4, 13, 2, 3, 8, 1, 6, 15, 12, 5, 10, 7],
                [0, 9, 14, 3, 4, 13, 2, 15, 8, 1, 6, 11, 12, 5, 10, 7],
                [0, 9, 14, 15, 4, 13, 2, 3, 8, 1, 6, 11, 12, 5, 10, 7],
            ][word]
            : [
                [0, 9, 14, 11, 4, 13, 2, 7, 8, 1, 6, 15, 12, 5, 10, 3],
                [0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11],
                [0, 9, 14, 7, 4, 13, 2, 11, 8, 1, 6, 3, 12, 5, 10, 15],
                [0, 9, 14, 11, 4, 13, 2, 7, 8, 1, 6, 15, 12, 5, 10, 3],
            ][word]

        let initialU: UInt32 = v5
            ? [0xbbb5de72, 0xd4638d5b, 0x92a5f73b, 0x89f8a1c9][word]
            : [0xca025ddc, 0x823dc546, 0xc9420583, 0xc298225f][word]
        let initialSigned = Int32(bitPattern: initialU)
        let initLE = CryptoPrimitives.le32(initialU)
        var rep = Data(capacity: 16)
        rep.append(initLE); rep.append(initLE); rep.append(initLE); rep.append(initLE)
        let xored = CryptoPrimitives.xorBytes(rep, key)

        var expanded = [Int](repeating: 0, count: 48)
        for i in 0..<16 { expanded[i] = Int(xored[i]) }

        var rounds = 8
        for i in 4..<12 {
            let at = 4 * (i - 1)
            var a = expanded[at]
            var b = expanded[at + 1]
            var c = expanded[at + 2]
            var d = expanded[at + 3]
            if (i & 3) == 0 {
                let shifted = Int(initialSigned >> (rounds & 24))
                let t = (shifted ^ box[b]) & 255
                b = box[c]
                c = box[d]
                d = box[a]
                a = t
            }
            rounds += 2
            expanded[at + 4] = a ^ expanded[at - 12]
            expanded[at + 5] = b ^ expanded[at - 11]
            expanded[at + 6] = c ^ expanded[at - 10]
            expanded[at + 7] = d ^ expanded[at - 9]
        }
        self.keys = (0..<12).map { Array(expanded[($0 * 4)..<($0 * 4 + 4)]) }
    }

    private func block(_ value: Data) -> Data {
        var rows = (0..<4).map { i in (0..<4).map { j in Int(value[value.startIndex + i * 4 + j]) } }
        func addCon(_ offset: Int) {
            for i in 0...3 {
                for j in 0...3 {
                    rows[i][j] ^= keys[offset + i][con[j]]
                }
            }
        }
        addCon(0)
        for round in 1...2 {
            for i in 0...3 {
                for j in 0...3 {
                    rows[i][j] = box[rows[i][j]]
                }
            }
            let before = rows
            for i in 0...3 { rows[i] = before[con[i]] }
            let flat = rows.flatMap { $0 }
            for i in 0...15 { rows[i / 4][i % 4] = flat[order[i]] }
            if round == 1 {
                for i in 0...3 {
                    let old = rows[i]
                    rows[i] = (0...3).map { old[con[$0]] }
                }
                @inline(__always)
                func xt(_ x: Int) -> Int {
                    ((x << 1) ^ ((x & 128) != 0 ? 0x1b : 0)) & 255
                }
                for i in 0...3 {
                    let t = rows[0][i] ^ rows[1][i] ^ rows[2][i] ^ rows[3][i]
                    let u = rows[0][i]
                    rows[0][i] = rows[0][i] ^ t ^ xt(rows[0][i] ^ rows[1][i])
                    rows[1][i] = rows[1][i] ^ t ^ xt(rows[1][i] ^ rows[2][i])
                    rows[2][i] = rows[2][i] ^ t ^ xt(rows[2][i] ^ rows[3][i])
                    rows[3][i] = rows[3][i] ^ t ^ xt(rows[3][i] ^ u)
                }
            }
            addCon(round * 4)
        }
        for i in 0...3 {
            for j in 0...3 {
                rows[i][j] ^= keys[4 + i][j]
            }
        }
        var out = Data(capacity: 16)
        for r in rows {
            for v in r { out.append(UInt8(truncatingIfNeeded: v)) }
        }
        return out
    }

    func encrypt(source: Data, iv: Data) -> Data {
        precondition(source.count >= 248)
        let src = [UInt8](source)
        var plaintext = [UInt8](repeating: 0, count: 32)
        let wire = v5 ? [6, 5, 3, 4, 2, 7, 1, 0] : [5, 6, 2, 4, 3, 1, 0, 7]
        let compact = v5 ? [1, 7, 3, 6, 2, 0, 4, 5] : [1, 6, 0, 7, 2, 4, 5, 3]
        for i in 0..<31 {
            for j in 0...7 {
                let bit = (Int(src[i * 8 + j]) >> wire[j]) & 1
                plaintext[i] |= UInt8(bit << compact[j])
            }
        }
        plaintext[31] = 1
        let ptData = Data(plaintext)
        let first = block(CryptoPrimitives.xorBytes(ptData.subdata(in: 0..<16), iv))
        let second = block(CryptoPrimitives.xorBytes(ptData.subdata(in: 16..<32), first))
        var key = Data(capacity: 32)
        key.append(first)
        key.append(second)
        let keyBytes = [UInt8](key)

        var out = src
        for i in 0..<31 {
            for j in 0...7 {
                let at = i * 8 + j
                let clearMask = ~UInt8(1 << wire[j])
                let bit = (Int(keyBytes[i]) >> compact[j]) & 1
                out[at] = (out[at] & clearMask) | UInt8(bit << wire[j])
            }
        }
        var finalData = Data(capacity: 1 + out.count)
        finalData.append(keyBytes[31])
        finalData.append(contentsOf: out)
        return finalData
    }
}
