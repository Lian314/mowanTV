<p align="center">
  <img src="assets/mowan-icon.png" width="160" alt="魔丸短剧 水墨哪吒图标" />
</p>

<h1 align="center">魔丸短剧</h1>

<p align="center">
  东方水墨书法风格原生短剧客户端 · iOS / iPadOS 26 · Android 手机 / 折叠屏 · Android TV 三端统一仓库
</p>

## 三端下载（GitHub Releases）

前往最新统一发布页 **[Releases (`v0.16.37`)](https://github.com/Lian314/mowanTV/releases/latest)** 一站下载三端安装包：

| 平台 | 包名 | 安装包 |
| --- | --- | --- |
| **iOS 26 / iPadOS 26**（iPhone / iPad 通用） | `com.mowanduanju.ios` | `mowan-duanju-ios-v0.16.37-universal-unsigned.ipa`（无签，支持 AltStore / SideStore / Sideloadly / 巨魔 / 爱思助手 / 自签） |
| **Android 手机 / 折叠屏**（Android 6.0+） | `com.mowanduanju.mobile` | [mowan-duanju-android-mobile-v0.16.37-universal.apk](releases/mowan-duanju-android-mobile-v0.16.37-universal.apk) |
| **Android TV 电视遥控版**（Android 6.0+） | `com.mowanduanju.tv` | [mowan-duanju-android-tv-v0.16.37-universal.apk](releases/mowan-duanju-android-tv-v0.16.37-universal.apk) |

## 仓库架构

```text
mowanTV/
├── android/                   # 统一 Android 多模块 Gradle 工程（共享协议与流媒体解密内核）
│   ├── core/                  # 共享核心模块 (com.mowanduanju.core)：片源、V5 验签、SM3/AES-CTR 解密、弹幕评论
│   ├── decoder-ffmpeg/        # 共享音频软解模块
│   ├── app-mobile/            # Android 手机 / 折叠屏版 (com.mowanduanju.mobile · 魔丸短剧)
│   └── app-tv/                # Android TV 电视遥控版 (com.mowanduanju.tv · 魔丸短剧 TV)
├── ios/                       # 原生 SwiftUI iOS 26 / iPadOS 26 通用版 (com.mowanduanju.ios · 魔丸短剧)
│   ├── MowanDuanju/           # Core / Player / State / UI / Assets.xcassets
│   ├── MowanDuanjuTests/      # 15 项加密、V5 签名契约与播控策略单测
│   └── project.yml            # XcodeGen 工程声明
├── releases/                  # 本地构建的安卓双端签名通用 APK
├── assets/                    # 品牌展示素材
└── .github/workflows/
    └── ios-ipa.yml            # macOS 26 云端自动运行 Swift XCTest、打包 IPA 并同步三端 Release
```

## 核心特性

- **新中式水墨视觉 + iOS 26 Liquid Glass**：玄墨鎏金（深色）/ 宣纸山水（浅色）等 6 套水墨主题，三端统一水墨哪吒图标与书法题签；iOS 26 自动启用原生液态玻璃播控与导航。
- **全形态原生交互**：
  - **iPhone / iPad (`ios/`)**：iPhone 悬浮底栏；iPad 原生 `NavigationSplitView` 侧边栏与双栏详情，支持分屏与台前调度；纯原生 `AVPlayer` + 本地回环加密解密代理 + 60/120Hz ProMotion 弹幕。
  - **Android 手机 / 折叠屏 (`android/app-mobile/`)**：全尺寸直板机与折叠屏展开态适配，支持手动横竖屏切换 + 折叠大屏 90° 无缝软旋转兜底。
  - **Android TV (`android/app-tv/`)**：大屏水墨书卷导航、Leanback TV 桌面横幅、遥控器方向键全链路焦点控制与扫码搜索/伴机投控。
- **移动端手势播控（iOS & Android 手机版一致）**：
  - 长按倍速：`< 2× → 2×`、`≥ 2× → 3×`，极简轻透明 `>>2×` / `>>3×` 紧贴**视频实际画面居中顶部**；
  - 上下滑切集：**上滑下一集**、**下滑上一集**（自动避开系统边缘手势）；
  - 独立 `−` / `+` 双按钮弹幕设置面板、选集、多清晰度与剧集评论。
  - **后台声音播放（后台听剧）**：手机 / 平板端支持切后台与息屏听剧（自动连播下一集、定时停止、iOS 锁屏/灵动岛播控 & Android 通知栏媒体控制），播控栏与设置页可随时一键开关。
- **纯净零打扰**：三端均无开屏广告与内置自动更新弹窗；未开启或退出后台听剧时无后台常驻进程。

## 本地构建与测试

### Android（手机版 + TV 版）
在 `android/` 下配置本机签名文件 `android/keystore.properties`（已被 `.gitignore` 忽略，切勿提交）后：

```bash
cd android
# 运行共享核心、手机版与 TV 版单元测试
./gradlew :core:test :app-mobile:testDebugUnitTest :app-tv:testDebugUnitTest
# 同时打包手机版与 TV 版签名 Release APK
./gradlew :app-mobile:assembleRelease :app-tv:assembleRelease
```

### iOS / iPadOS (`ios/`)
需要 macOS + Xcode 16/26 与 [XcodeGen](https://github.com/yonaskolb/XcodeGen)：

```bash
cd ios
brew install xcodegen
xcodegen generate
open MowanDuanju.xcodeproj
```

## 开源许可与声明

- 本项目源码采用 [GPL-3.0](LICENSE) 开源许可发布，仅供个人学习与技术交流。
- 视频、封面、榜单等在线内容均来源于公开第三方片源接口，其著作权归各自权利人所有。
