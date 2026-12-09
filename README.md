<p align="center">
  <img src="assets/mowan-icon.png" width="160" alt="魔丸短剧 水墨哪吒图标" />
</p>

<h1 align="center">魔丸短剧</h1>

<p align="center">
  东方水墨书法风格原生短剧客户端 · Android（手机 / 折叠屏） & iOS 26 / iPadOS 26（iPhone / iPad）双端原生适配
</p>

## 特性一览

- **新中式水墨视觉系统 + iOS 26 Liquid Glass**：默认跟随系统深浅色（深色「玄墨鎏金」/ 浅色「宣纸山水」），顶部一键切换明暗主题，另内置徽墨夜山、青绿千里、墨竹松烟、月白素笺等主题；iOS 26 / iPadOS 26 自动启用原生液态玻璃播控条与悬浮标签栏。
- **全形态响应式排版**：
  - **Android (`kotlin-tv/`)**：适配小屏手机、大屏直板机、折叠屏（折叠态 & 展开大屏）及横竖屏安全区。
  - **iOS / iPadOS (`ios-app/`)**：iPhone 底部悬浮 TabView + 紧凑单栏详情；iPad 原生 `NavigationSplitView` 侧边栏 + 双栏详情与多列海报网格，完整支持分屏多任务与台前调度（Stage Manager）。
- **横竖屏自由切换 + 90° 无缝软旋转兜底**：支持手动一键横竖屏切换，并实时同步物理重力旋转；在折叠屏展开态或 iPad 分屏/台前调度限制系统旋转时，自动启用应用内 90° 软旋转（不断流、手势与安全区同步映射）。
- **丝滑手势播控**：
  - **长按倍速**：当前倍速 `< 2×` 时长按触发 **2×**，当前倍速 `≥ 2×` 时长按触发 **3×**，并在**视频实际画面的居中顶部贴边**显示极简轻透明 `>>2×` / `>>3×` 提示，松手自动恢复；
  - **上下滑切集**：画面 **下滑下一集**、**上滑上一集**（自动避开系统边缘手势）；
  - **横滑调进度 / 双击暂停播放 / 单击呼出控制栏**。
- **弹幕与观剧生态**：60fps 滚动弹幕 + 独立 `−` / `+`（`‹` / `›`）双按钮弹幕设置面板、选集、多档清晰度、剧集评论、本机收藏与观看历史、自动连播。
- **纯净零打扰**：无开屏广告、无内置自动更新弹窗、无后台常驻服务、iOS 端零第三方依赖（纯原生 `SwiftUI` + `AVFoundation` + 本地回环加密解密流代理）。

## 下载安装

### Android 版（手机 / 折叠屏）
最新通用签名 Release APK（支持 `arm64-v8a` / `armeabi-v7a`，Android 6.0+）：
- [releases/mowan-duanju-v0.16.30-universal.apk](releases/mowan-duanju-v0.16.30-universal.apk)

### iOS 26 / iPadOS 26 版（iPhone / iPad Universal）
通过 GitHub Actions `macos-26` + Xcode 26 云端自动运行 `XCTest` 并打包无签通用 `.ipa`：
- **GitHub Releases 直接下载**：[Releases (`ios-latest`)](https://github.com/Lian314/mowanTV/releases/tag/ios-latest)
- **GitHub Actions 构建产物**：[Actions — Build iOS 26 IPA](https://github.com/Lian314/mowanTV/actions/workflows/ios-ipa.yml)

> iOS 无签 `.ipa` 可使用 **AltStore / SideStore / Sideloadly / 爱思助手 / 巨魔（TrollStore）/ 个人开发者自签证书** 安装到 iPhone 与 iPad。

## 本地构建与测试

### Android (`kotlin-tv/`)
配置本地签名文件 `kotlin-tv/keystore.properties` 后：
```bash
cd kotlin-tv
./gradlew :core:test :app:testDebugUnitTest
./gradlew :app:assembleRelease
```

### iOS / iPadOS (`ios-app/`)
需要 macOS + Xcode 16/26 与 [XcodeGen](https://github.com/yonaskolb/XcodeGen)：
```bash
cd ios-app
brew install xcodegen
xcodegen generate
open MowanDuanju.xcodeproj
```

## 开源许可与声明

- 本项目源码采用 [GPL-3.0](LICENSE) 开源许可发布，仅供个人学习与技术交流。
- 视频、封面、榜单等在线内容均来源于公开第三方片源接口，其著作权归各自权利人所有。
