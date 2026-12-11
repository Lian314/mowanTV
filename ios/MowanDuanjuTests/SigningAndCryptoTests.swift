// SPDX-License-Identifier: GPL-3.0-only
import XCTest
@testable import MowanDuanju

final class SigningAndCryptoTests: XCTestCase {
    // MARK: - V5 Playback Envelope Contract (Bit-for-Bit Parity with Android)

    func testRequestSignerV5MatchesVerifiedPlaybackWireContract() throws {
        let identity: [(String, String)] = [
            ("device_id", "123"),
            ("iid", "456"),
            ("cdid", "synthetic"),
            ("version_name", "7.4.5.32"),
            ("channel", "update_64"),
            ("os_version", "16"),
            ("device_type", "TestTV"),
        ]
        let body = Data(base64Encoded: "H4sIAAECAwQ=")!
        let signer = RequestSigner(
            clock: { 1_800_000_000_000 },
            device: identity,
            random: { 0.5 },
            processNonce: "synthetic",
            mobileV5: true
        )

        let actual = try signer.signPlayback(
            base: "https://example.test/model",
            values: identity,
            body: body,
            now: 1_800_000_000_000
        )

        XCTAssertEqual(
            actual.url,
            "https://example.test/model?device_id=123&iid=456&cdid=synthetic&version_name=7.4.5.32&channel=update_64&os_version=16&device_type=TestTV&_rticket=1800000000003"
        )
        XCTAssertEqual(
            actual.headerValue("x-medusa"),
            "BdJJay2ZBqFJp0QoP2fnRyK/hT0AAAABG8oAAACEAcwHGF+SanElRniZbR4YdDyovtRIIYV7S/XaQGodPNLMH6HyV5nQ/3Hcd/0MKZULOQYSitNcQsrva0hl6INUeVl6oXADlthZwsAEqQ2N5Be023vSUHD9PkwV5cDBycVZCuw+r1JWJqrMQ3nGpR9G+uWrv43GGfZLv81GrobfYNpQQsGGsEhEYcVdIBAimZgjkhdaqpKWQjvJJCGGltqAm2QNcAsrMSLVuvndos1UtDSjXk+jU66Uw8ROuQacM9wZ3LUnMTAe0VdEhsIvbFCHAA4Bqerw+xnaU3xH/0OjHl07m6RXmdst2jvgYcIW3RKTlAjBdI1fpMvWzLfUE56hY4HRxfoa8hNcy8HOcxYN198HIQ6XtmSdzcNIoiKZMhA/V/xvOm4RR9KP14bSuEeTQUebQWCIBKuIkqJ+ivJWzrvYOThQJnRQinJTUobfxrlmJH1mnC5VOsjP78I5fyC9fv81+yyWp4tNry1TclC7Nyzi8tcWh6kzuZdM52GSUi5vMqfgaWdtot7gGK4vP13qA6xfVEgqKRUo5cqgvtHQvpsZ2nygBZBg1b1dRJrk7dTXEdZk7H+PUlWbFPy2RA/zd9BnIFE5Fmryzl6uiXOQKO6KBUoAqLcA0hoNZexgxrlt3DDQPL5eFSyKOyYOIYzWBACfcVCOO57y5w/TB+8DHYX1rcbByOBvVRihizrrLId2Ov8kfHYXThb/OUIOeYOb9QK0MY4+loU0QoYCj0WRLzIgKovV/q70JT5GGI/IbNJGlgg+ce2rw8EGGwryaylKdjVXU2cD0lL3qjTfp4QNXMf0knPJpv//f////3//AIA="
        )
        XCTAssertEqual(actual.headerValue("x-helios"), "AAAAgOldh6XkgPCcSOD+1hk6geYVwA9oX+NbtYeS3DNddvJe")
        XCTAssertEqual(actual.headerValue("x-khronos"), "1800000000")
        XCTAssertEqual(actual.headerValue("x-ss-stub"), "8311EA30C1C81ED466F1C2D5BB128C5F")
        XCTAssertEqual(actual.headerValue("Content-Type"), "application/json; charset=utf-8")
    }

    // MARK: - AesV3 V5 Carrier Vectors

    func testAesV3V5CarrierMatchesAllFourTimestampVariants() {
        let source = CryptoPrimitives.hexDecode(
            "13385d82a7ccf1163b6085aacff4193e6388add2f71c41668bb0d5fa1f44698eb3d8fd22476c91b6db00254a6f94b9de03284d7297bce1062b50759abfe4092e53789dc2e70c31567ba0c5ea0f34597ea3c8ed12375c81a6cbf0153a5f84a9cef3183d6287acd1f61b40658aafd4f91e43688db2d7fc21466b90b5daff24496e93b8dd02274c7196bbe0052a4f7499bee3082d52779cc1e60b30557a9fc4e90e33587da2c7ec11365b80a5caef14395e83a8cdf2173c6186abd0f51a3f6489aed3f81d42678cb1d6fb20456a8fb4d9fe23486d92b7dc01264b7095badf04294e7398bde2072c51769bc0e50a2f54799ec3e80d32577ca1c6eb10355a7fa4c9ee13385d82a7ccf1163b6085aacff4193e6388add2f71c41668bb0d5fa1f44698eb3d8fd22476c91b6db00254a"
        )
        let key = CryptoPrimitives.hexDecode("000102030405060708090a0b0c0d0e0f")
        let iv = CryptoPrimitives.hexDecode("101112131415161718191a1b1c1d1e1f")

        let expected: [(Int32, String)] = [
            (1_800_000_000, "0653385d92a3ccf3177b608dbacbf41b3f23a8a5c2f79c4367cb90ddea1b44698fb3f8fd3243ec91b79b002d4a6b14bbdf03084d7293bce1066b70759abb640b2f53589dd2e78c33567ba0c5ea0bb45b7fa3e8e51233dc81a78bf01d2a5f04abceb3383572872cd3f65b406d9aab54f91e436885a2d37c21462b90bddaffa4496ed398dd12234c7196bbe00d3a4bf499bfa3282542779cc1e74b105d7a9bc4eb0e337875b2c36c11365ba0adcaef94395fc3a8cde217bc6387abf0fd1a3b648baf93d81552670cb1d6fb004d6a8fb4dbfe63486d92b7dc03264b5095badf84294e33b8bdf203ac51769bc0ed1a2fd4799fc3c80d2253fca3c6eb10355a7fa4c9ee13385d82a7ccf1163b6085aacff4193e6388add2f71c41668bb0d5fa1f44698eb3d8fd22476c91b6db00254a"),
            (1_800_000_001, "7253185592a7ccf3177b408dbacb74193e63a8a5d2f39c4366cb90d5fa1f44698fb3d8fd32476c91b6db00254a6f94bbde0308457293bce3076b707d9abf64092f137895d2e30c33567b80c5fa0f34597fe3e8e51237dc83a68bd0152a5b84abcff3183562832cd3f71b606d8aaf54fb1f03688db2d37c21462bb0bdcaff24496fd3b8d502274c7197bbc0052a4f749bbea3282d52771cc1e60b105d7a9fc4eb0e737875a2c76c11375ba0a5caeb14395e8388c5e217bc6186ebd0fd1a3b648baf93f81d52638cb1d7fb00457a8f34d9ff23686d92b7dc01274b509dbadf84294e3398b5f207ac51779bc0e50a2fd4799fc3c80d3257fca1c7eb10355a7fa4c9ee13385d82a7ccf1163b6085aacff4193e6388add2f71c41668bb0d5fa1f44698eb3d8fd22476c91b6db00254a"),
            (1_800_000_002, "5553185592a3ccf1173b408daacff41b3f6388add2f71c4167cb90ddea1fc46b8ff3f8f52243ec91b6db20255a6b14b9de0328457297bce1072b707d8abfe40b2f13589dd2e38c31567b80c5fa0bb45b7fa3c8ed02335c83a68bf01d3a5f04abcef3383d6287acd1f75b60658aabd4f91e034885a2d7fc21466bb0bddaffa44b6ed3b8d502274c7196fbe00d3a4b749bbee3282d52731cc1e64b30556a9fc4e90f33587da2c36c13365ba0adcaeb94395e83a8cde217bc6386ebd0f50a3fe489ae93f81542638cb1d7bb004d7a8fb4d9fe63486592b3dc03274b7095badb84294f73b8b5e207ac5377dbe0ed0a2bd47b9f83c8052257fca3c7eb10355a7fa4c9ee13385d82a7ccf1163b6085aacff4193e6388add2f71c41668bb0d5fa1f44698eb3d8fd22476c91b6db00254a"),
            (1_800_000_003, "4b13185d82a34cf3177b608dbacbf41b3e63a8adc2f79c4367cbb0d5fa1fc46b8fb3d8f53243ec93b69b20254a6f14bbdf03084d6293bce3072b70758abf640b2e535895d2e30c31567ba0cdfa0fb45b7fe3e8ed0233dc81a7cbd01d2a5f84abcef338356287acd3f71b406d8aabd4fb1e03688da2d7fc23462bb0bdcaffa44b6e9398d50223cc7196bbc00d3a4f7499bfe3282d42739cc3e64b105d7a9f44e90f735875a2c7ec13375b80a5caef143b5fc3a8c5e217bc6186ebd0f51a3f6489ae93d81552630cb3d7fb20457a8b34d9fe23486d92b7dc03264b509dbadb842b4e73b8b5f207ac5377dbe0ed0a2bd4799e83c80d3253fca1c7eb10355a7fa4c9ee13385d82a7ccf1163b6085aacff4193e6388add2f71c41668bb0d5fa1f44698eb3d8fd22476c91b6db00254a"),
        ]

        for (ts, hexExpected) in expected {
            let actual = AesV3(key: key, timestamp: ts, v5: true).encrypt(source: source, iv: iv)
            XCTAssertEqual(CryptoPrimitives.hexEncode(actual), hexExpected, "carrier ts=\(ts)")
        }
    }

    // MARK: - HashF13 Digest Vectors

    func testRequestSignerHashF13MatchesSdkDigestVectors() {
        let signer = RequestSigner(mobileV5: true)
        let vectors: [(Int32, String, String, String)] = [
            (1_800_000_000, "97f67a81cea547c71c76702cc529330762c14971d85f3c335467579d1e9c15e3", "0ff85a33ee8c8aa4f59a843d5199909f", "ca03ec7a0c2444b3dcccf33453d02579"),
            (1_800_000_001, "959b0479339d92d4ab2c428cff3daa0349a78072e56115d2fd8181ef00ef722d", "49783eb0095375c17655cdc1ff329874", "a1376d7977abbc1dbc536aae0429ac2c"),
            (1_800_000_002, "37c02962735148636add7f1430394e36013faedcd015f1c5519773153b0efc81", "c9ee9a33be57c4125ee742ee67f68cff", "acadd6dc830f1d3249c77c86d1a03ab7"),
            (1_800_000_003, "1ec50c23a9d19b673a4b7037cc51f20b594f04d37234da13b52321f5fd1c7a18", "fcd833cf4fa23db062ea04a99de1f6f1", "7f18dac9add0b303bc6fdd4bfd181b39"),
        ]
        for (ts, qHex, bHex, expectedDigest) in vectors {
            let res = signer.hashF13(
                query: CryptoPrimitives.hexDecode(qHex),
                body: CryptoPrimitives.hexDecode(bHex),
                ts: ts
            )
            XCTAssertEqual(res.count, 20)
            XCTAssertEqual(CryptoPrimitives.hexEncode(res.prefix(16)), expectedDigest, "ts=\(ts)")
            XCTAssertEqual(res[16] & 0x24, 0x24)
        }
    }

    // MARK: - Comment Signer

    func testCommentSignerProducesDeterministicHeaders() throws {
        let signer = CommentSigner()
        let nonce = Data([0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10])
        let headers = try signer.headers(
            query: "book_id=123&group_id=456&aid=8662",
            now: 1_800_000_000_000,
            nonce: nonce
        )
        XCTAssertEqual(headers["X-Khronos"], "1800000000")
        XCTAssertEqual(headers["X-Gorgon"]?.count, 52)
        XCTAssertTrue(headers["X-Gorgon"]?.hasPrefix("8404") == true)
        XCTAssertFalse((headers["X-Ladon"] ?? "").isEmpty)
        XCTAssertGreaterThan((headers["X-Argus"] ?? "").count, 100)
    }

    // MARK: - MediaCrypto NIST AES-128-CTR + ISO BMFF Box Rewriting

    private let nistKey = CryptoPrimitives.hexDecode("2b7e151628aed2a6abf7158809cf4f3c")
    private let nistIv = CryptoPrimitives.hexDecode("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
    private let nistPlain = CryptoPrimitives.hexDecode(
        "6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e5130c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710"
    )
    private let nistEncrypted = CryptoPrimitives.hexDecode(
        "874d6191b620e3261bef6864990db6ce9806f66b7970fdff8617187bb9fffdff5ae4df3edbd5d35e5b4f09020db03eab1e031dda2fbe03d1792170a0f3009cee"
    )

    func testMediaCryptoNistCtrAcrossUnalignedRanges() throws {
        let prefix = Data(repeating: 0x66, count: 23)
        let suffix = Data(repeating: 0x77, count: 12)
        let source = prefix + nistEncrypted + suffix
        let expected = prefix + nistPlain + suffix
        let prepared = MediaCrypto.Prepared(
            header: Data(),
            samples: [MediaCrypto.Sample(start: 23, end: 87, iv: nistIv, encryptedOffset: 0)]
        )

        for start in 0..<source.count {
            let maxLen = min(29, source.count - start)
            for len in 1...maxLen {
                let slice = source.subdata(in: start..<(start + len))
                let actual = try MediaCrypto.decrypt(slice, start: Int64(start), key: nistKey, prepared: prepared)
                XCTAssertEqual(actual, expected.subdata(in: start..<(start + len)), "range \(start)+\(len)")
            }
        }
    }

    func testMediaCryptoSubsamplesContinueCtrOffset() throws {
        let source = Data([1, 2, 3])
            + nistEncrypted.subdata(in: 0..<21)
            + Data([4, 5])
            + nistEncrypted.subdata(in: 21..<64)
        let expected = Data([1, 2, 3])
            + nistPlain.subdata(in: 0..<21)
            + Data([4, 5])
            + nistPlain.subdata(in: 21..<64)
        let prepared = MediaCrypto.Prepared(
            header: Data(),
            samples: [
                MediaCrypto.Sample(start: 3, end: 24, iv: nistIv, encryptedOffset: 0),
                MediaCrypto.Sample(start: 26, end: 69, iv: nistIv, encryptedOffset: 21),
            ]
        )
        XCTAssertEqual(try MediaCrypto.decrypt(source, start: 0, key: nistKey, prepared: prepared), expected)
        XCTAssertEqual(
            try MediaCrypto.decrypt(source.subdata(in: 22..<47), start: 22, key: nistKey, prepared: prepared),
            expected.subdata(in: 22..<47)
        )
    }

    private func mp4Box(_ type: String, _ body: Data) -> Data {
        CryptoPrimitives.be32(Int32(body.count + 8)) + Data(type.utf8) + body
    }

    func testMediaCryptoRewritesEncvToAvc1AndSinfToFree() throws {
        let ftyp = mp4Box("ftyp", Data("isom0000".utf8))
        func buildMoov(offset: Int32) -> Data {
            let entry = mp4Box("encv", Data(count: 78) + mp4Box("sinf", mp4Box("frma", Data("avc1".utf8))))
            let stsd = mp4Box("stsd", Data(count: 4) + CryptoPrimitives.be32(Int32(1)) + entry)
            let stsz = mp4Box("stsz", Data(count: 4) + CryptoPrimitives.be32(Int32(16)) + CryptoPrimitives.be32(Int32(1)))
            let stsc = mp4Box(
                "stsc",
                Data(count: 4)
                    + CryptoPrimitives.be32(Int32(1))
                    + CryptoPrimitives.be32(Int32(1))
                    + CryptoPrimitives.be32(Int32(1))
                    + CryptoPrimitives.be32(Int32(1))
            )
            let stco = mp4Box("stco", Data(count: 4) + CryptoPrimitives.be32(Int32(1)) + CryptoPrimitives.be32(Int32(4096)))
            let saiz = mp4Box("saiz", Data(count: 4) + Data([8]) + CryptoPrimitives.be32(Int32(1)))
            let saio = mp4Box("saio", Data(count: 4) + CryptoPrimitives.be32(Int32(1)) + CryptoPrimitives.be32(offset))
            return mp4Box(
                "moov",
                mp4Box("trak", mp4Box("mdia", mp4Box("minf", mp4Box("stbl", stsd + stsz + stsc + stco + saiz + saio))))
                    + mp4Box("free", nistIv.prefix(8))
            )
        }
        let initial = ftyp + buildMoov(offset: 0)
        let full = ftyp + buildMoov(offset: Int32(initial.count - 8))

        let prepared = try MediaCrypto.prepare(full, key: nistKey)
        let ascii = String(data: prepared.header, encoding: .isoLatin1) ?? ""
        XCTAssertTrue(ascii.contains("avc1"))
        XCTAssertFalse(ascii.contains("encv"))
        XCTAssertFalse(ascii.contains("sinf"))
        XCTAssertEqual(prepared.samples.count, 1)
        XCTAssertEqual(prepared.samples[0].start, 4096)
        XCTAssertEqual(prepared.samples[0].end, 4112)
        XCTAssertEqual(try MediaCrypto.headerEnd(full, total: 5000), full.count)
    }

    // MARK: - GZIP & SM3 Sanity

    func testSm3StandardTestVector() {
        // GB/T 32905-2016 standard test vector: SM3("abc")
        let digest = CryptoPrimitives.sm3(Data("abc".utf8))
        XCTAssertEqual(
            CryptoPrimitives.hexEncode(digest),
            "66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0"
        )
    }

    func testGzipProducesValidRfc1952Header() {
        let compressed = CryptoPrimitives.gzipCompress(Data("{\"item_id\":\"123456\"}".utf8))
        XCTAssertGreaterThan(compressed.count, 10)
        XCTAssertEqual(compressed[0], 0x1F)
        XCTAssertEqual(compressed[1], 0x8B)
        XCTAssertEqual(compressed[2], 0x08)
    }

    // MARK: - App Search HTTP 444 Fallback Payload Parsing

    func testAppSearchPayloadParsesMultiSeasonLynxDataAndCursors() throws {
        let json = """
        {
          "code": 0,
          "search_tabs": [
            {
              "tab_type": 19,
              "has_more": 1,
              "search_id": "sid_123",
              "passback": "pb_456",
              "next_offset": "20",
              "data": [
                {
                  "cell_name": "战神归来",
                  "video_data": [
                    {
                      "series_id": "70001",
                      "series_name": "<em>战神</em>归来第一季",
                      "cover": "https://img.example/1.jpg",
                      "episode_cnt": 80,
                      "sub_title": "都市 · 逆袭"
                    },
                    {
                      "series_id": "70002",
                      "series_name": "战神归来第二季",
                      "cover_url": "https://img.example/2.jpg",
                      "episode_cnt": 60,
                      "sub_title": "都市 · 热血"
                    }
                  ],
                  "lynx_data": "{\\"cell_data\\":[{\\"book_id\\":\\"70003\\",\\"video_data\\":{\\"series_id\\":\\"70003\\",\\"title\\":\\"无关推荐剧\\",\\"cover\\":\\"https://img.example/3.jpg\\"}}]}"
                }
              ]
            }
          ]
        }
        """
        let page = try ContentAPI.parseAppSearchPayload(json, tabType: 19, keyword: "战神归来第一季")
        XCTAssertTrue(page.hasMore)
        XCTAssertEqual(page.searchId, "sid_123")
        XCTAssertEqual(page.passback, "pb_456")
        XCTAssertEqual(page.nextOffset, 20)
        // Keeps exact season + second season (strips 第X季), filters unrelated recommendation
        XCTAssertEqual(page.items.map(\.id), ["70001", "70002"])
        XCTAssertEqual(page.items[0].title, "战神归来第一季")
        XCTAssertEqual(page.items[0].badge, "全 80 集")
    }
}
