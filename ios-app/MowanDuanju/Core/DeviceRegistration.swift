// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Anonymous device registration (`POST /service/2/device_register/`) and shared session cache.
enum DeviceRegister {
    private static let endpoint = "https://log5-applog-lf.fqnovel.com/service/2/device_register/?tt_data=a&cronet_version=8d40f833_2026-03-03&ttnet_version=4.2.243.31-douyin&use_store_region_cookie=1"
    private static let contentType = "application/octet-stream;tt-data=a"
    private static let magic = Data([0x74, 0x63, 0x05, 0x10, 0x00, 0x00])
    private static let kdfSalt = CryptoPrimitives.hexDecode(
        "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
    )

    struct Registered: Sendable {
        let deviceId: String
        let installId: String
        let cookies: [String: String]
    }

    static func ttEncrypt(_ data: Data) throws -> Data {
        var rnd = Data(count: 32)
        for i in 0..<32 { rnd[i] = UInt8.random(in: 0...255) }
        var kdfIn = CryptoPrimitives.sha512(rnd)
        kdfIn.append(kdfSalt)
        let derived = CryptoPrimitives.sha512(kdfIn)

        var body = CryptoPrimitives.sha512(data)
        body.append(data)
        let padding = 16 - (body.count % 16)
        body.append(contentsOf: [UInt8](repeating: UInt8(padding), count: padding))

        let encrypted = try CryptoPrimitives.aesCBCCrypt(
            encrypt: true,
            pkcs7Padding: false,
            key: derived.subdata(in: 0..<16),
            iv: derived.subdata(in: 16..<32),
            data: body
        )
        var out = Data(capacity: 6 + 32 + encrypted.count)
        out.append(magic)
        out.append(rnd)
        out.append(encrypted)
        return out
    }

    static func register(using session: URLSession) async throws -> Registered {
        let now = Int64(Date().timeIntervalSince1970 * 1000.0)
        let device = VendorConstants.deviceOrdered
        let header: [String: Any] = [
            "display_name": "红果免费短剧",
            "update_version_code": 73932,
            "manifest_version_code": 73932,
            "app_version_minor": "7.3.9.32",
            "aid": 8662,
            "channel": orderedLookup(device, "channel") ?? "update_64",
            "package": "com.phoenix.read",
            "app_version": "7.3.9.32",
            "version_code": 73932,
            "sdk_version": "3.7.0-rc.34-fanqie-xiaoshuo",
            "sdk_target_version": 29,
            "git_hash": "3a88f4e",
            "os": "Android",
            "os_version": orderedLookup(device, "os_version") ?? "16",
            "os_api": Int(orderedLookup(device, "os_api") ?? "36") ?? 36,
            "device_model": orderedLookup(device, "device_type") ?? "25053RT47C",
            "device_brand": orderedLookup(device, "device_brand") ?? "Redmi",
            "device_manufacturer": orderedLookup(device, "device_brand") ?? "Redmi",
            "cpu_abi": orderedLookup(device, "host_abi") ?? "arm64-v8a",
            "release_build": "b5e187f",
            "density_dpi": Int(orderedLookup(device, "dpi") ?? "520") ?? 520,
            "display_density": "mdpi",
            "resolution": (orderedLookup(device, "resolution") ?? "1280*2772").replacingOccurrences(of: "*", with: "x"),
            "language": "zh",
            "timezone": 8,
            "access": "wifi",
            "not_request_sender": 0,
            "carrier": "CHINA MOBILE",
            "mcc_mnc": "46000",
            "rom": "eng.root.20231116.160340",
            "rom_version": "W528JS release-keys",
            "cdid": UUID().uuidString.lowercased(),
            "sig_hash": "56a962410c494bbaf0b58dba20cae56f",
            "openudid": String(UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased().prefix(16)),
            "clientudid": UUID().uuidString.lowercased(),
            "ipv6_list": [],
            "region": "CN",
            "tz_name": "Asia/Shanghai",
            "tz_offset": 28800,
            "sim_region": "cn",
            "sim_serial_number": [],
            "oaid_may_support": false,
            "req_id": UUID().uuidString.lowercased(),
            "device_platform": "android",
            "custom": [
                "account_region_src": "fallback",
                "host_bit": 64,
                "account_region": "cn",
                "dragon_device_type": "phone",
            ],
            "pre_installed_channel": "",
            "apk_first_install_time": now,
            "is_system_app": 0,
            "sdk_flavor": "china",
            "guest_mode": 0,
        ]
        let payloadObj: [String: Any] = [
            "magic_tag": "ss_app_log",
            "header": header,
            "_gen_time": now,
        ]
        let jsonData = try JSONSerialization.data(withJSONObject: payloadObj)
        let body = try ttEncrypt(CryptoPrimitives.gzipCompress(jsonData))

        var req = URLRequest(url: URL(string: endpoint)!)
        req.httpMethod = "POST"
        req.httpBody = body
        req.setValue(VendorConstants.appUA, forHTTPHeaderField: "User-Agent")
        req.setValue(contentType, forHTTPHeaderField: "Content-Type")
        req.setValue("gzip", forHTTPHeaderField: "log-encode-type")
        req.setValue("8662", forHTTPHeaderField: "x-ss-dp")
        req.setValue(String(now), forHTTPHeaderField: "x-ss-req-ticket")
        req.setValue("4.0.3.cn", forHTTPHeaderField: "x-vc-bdturing-sdk-version")
        req.setValue("101", forHTTPHeaderField: "lc")
        req.setValue("2", forHTTPHeaderField: "sdk-version")
        req.setValue("5051452", forHTTPHeaderField: "passport-sdk-version")
        req.setValue("-8|50:51:59:30:40:47:49:39", forHTTPHeaderField: "x-neptune")
        req.setValue(CryptoPrimitives.hexEncode(CryptoPrimitives.md5(body), uppercase: true), forHTTPHeaderField: "x-ss-stub")
        req.setValue("gzip, deflate", forHTTPHeaderField: "Accept-Encoding")

        let (data, response) = try await session.data(for: req)
        guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            throw NSError(domain: "MowanDevice", code: -1, userInfo: [NSLocalizedDescriptionKey: "播放设备初始化失败，请稍后重试"])
        }
        guard let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw NSError(domain: "MowanDevice", code: -2, userInfo: [NSLocalizedDescriptionKey: "播放设备响应异常"])
        }
        let did = stringField(obj, "device_id_str") ?? stringField(obj, "device_id") ?? ""
        let iid = stringField(obj, "install_id_str") ?? stringField(obj, "install_id") ?? ""
        guard !did.isEmpty, !iid.isEmpty, did != "0", iid != "0" else {
            throw NSError(domain: "MowanDevice", code: -3, userInfo: [NSLocalizedDescriptionKey: "播放设备注册未生效，请重试"])
        }

        var cookies: [String: String] = [:]
        if let url = http.url {
            let headerFields = http.allHeaderFields as? [String: String] ?? [:]
            for c in HTTPCookie.cookies(withResponseHeaderFields: headerFields, for: url) {
                cookies[c.name] = c.value
            }
        }
        return Registered(deviceId: did, installId: iid, cookies: cookies)
    }

    private static func stringField(_ obj: [String: Any], _ key: String) -> String? {
        guard let v = obj[key] else { return nil }
        if let s = v as? String, !s.isEmpty { return s }
        if let n = v as? NSNumber { return n.stringValue }
        return nil
    }
}

actor PlaybackDeviceSession {
    static let shared = PlaybackDeviceSession()

    struct Profile: Sendable {
        let values: [(String, String)]
        let cookie: String
        let v5Signer: RequestSigner
        let commentSigner: RequestSigner
    }

    private var cached: Profile?
    private var lastRotation = Date.distantPast
    private let anonymousSession: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.httpShouldSetCookies = false
        cfg.httpCookieStorage = nil
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 30
        return URLSession(configuration: cfg)
    }()

    func profile() async throws -> Profile {
        if let existing = cached { return existing }
        let built = try await registerFresh()
        cached = built
        return built
    }

    func rotateIfAllowed() async -> Profile? {
        guard Date().timeIntervalSince(lastRotation) >= 30 else { return cached }
        lastRotation = Date()
        guard let fresh = try? await registerFresh() else { return nil }
        cached = fresh
        return fresh
    }

    private func registerFresh() async throws -> Profile {
        let reg = try await DeviceRegister.register(using: anonymousSession)
        let cdid = UUID().uuidString.lowercased()
        let values = mergedOrdered(VendorConstants.deviceOrdered, [
            ("device_id", reg.deviceId),
            ("iid", reg.installId),
            ("cdid", cdid),
        ])
        let keep: Set<String> = ["install_id", "ttreq", "store-region", "store-region-src"]
        let cookieStr = reg.cookies
            .filter { keep.contains($0.key) }
            .map { "\($0.key)=\($0.value)" }
            .joined(separator: "; ")
        return Profile(
            values: values,
            cookie: cookieStr,
            v5Signer: RequestSigner(device: values, mobileV5: true),
            commentSigner: RequestSigner(device: values, mobileV5: false)
        )
    }
}
