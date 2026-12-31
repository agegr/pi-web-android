# Pi Web 安卓版

[English](README.md)

在任何网络下，用安卓手机打开家里的 [Pi Web](https://github.com/agegr/pi-web)。扫一次码就行，不用注册账号、不占用 VPN，也不用配置 HTTPS。

**[下载 APK](https://github.com/agegr/pi-web-android/releases/latest/download/pi-web-android.apk)**

> **早期版本。** 需要带有**手机远程访问**的最新 Pi Web 桌面版（[agegr/pi-web#2361](https://github.com/agegr/pi-web/pull/2361)）。

## 使用

1. 在 Mac 或 Windows 电脑上，打开 Pi Web 的菜单，选择**连接手机…**。
2. 在这个应用里选择**扫描二维码**。

应用会自动连接、登录并显示 Pi Web。界面来自电脑，所以平时只需要更新电脑上的 Pi Web。应用自己有新版本时，电脑列表上方会提示。

扫描另一台电脑的二维码就能添加它。要切换时，长按应用图标，或者从页面一直返回，就会看到电脑列表，可以打开、删除或添加电脑。每台是一张卡片，显示上次离开时的画面，这张图只存在手机上。每台的登录状态分开保存；应用打开时，最近用过的三台会保持连接，切换回去不用等。

安卓会冻结后台应用，所以切回来时可能要等一下重连。打开电脑列表下方的**后台保持连接并提醒**可以避免，会话跑完或等你回答时也会通知你（需要比 0.26.1 更新的 Pi Web）。它会显示一条常驻通知，默认关闭。有些手机还需要在系统的电池设置里允许应用后台运行。

需要安卓 10 或以上的 64 位 ARM 手机。

## 工作方式

- 应用内置 [EasyTier](https://github.com/EasyTier/EasyTier)，让手机和电脑直接连接并加密。它不占用 VPN，其他 VPN 应用可以照常使用。
- Pi Web 出现在手机自己的 `http://127.0.0.1:<端口>`，由应用里的 WebView 显示。
- 二维码里有内网密钥、一个只能用一次的登录码，以及电脑的身份信息。应用会先核对电脑自己的密钥，再发送任何内容，所以别的设备拿到内网密钥也不能冒充它。密码不会离开电脑。
- 每台电脑在手机上都是 `127.0.0.1`，所以各用一个独立的 WebView 配置。WebView 太旧、不支持这个功能时，切换后需要重新输入密码。
- 连上后，应用会向电脑获取电脑名、节点和 EasyTier 的设置，有变化就从下次连接开始使用（需要比 0.26.1 更新的 Pi Web）。电脑会得到手机的名字，用来显示已连接的手机。
- 电脑断开时，应用会自动重连，并显示进行到哪一步，连上后也会提示。
- EasyTier 有[一处改动](scripts/easytier.patch)：新连接在开始时每半秒找一次电脑，而不是每五秒一次；询问丢失时，一秒后就重问。

有些网络之间无法直接连接，这时流量会经过服务器中转，服务器看不到内容，但速度较慢。

## 构建

```bash
scripts/build-native.sh   # 编译 EasyTier 的库，只需一次
./gradlew assembleRelease
```

第一步需要 [rustup](https://rustup.rs)、`cargo install cargo-ndk`、`protoc`，以及放在 `ANDROID_NDK_HOME` 的 Android NDK 26.0.10792818；第二步需要 JDK 17 或以上和 Android SDK。完整步骤见[工作流](.github/workflows/ci.yml)。

## 发布

只需一次：在自己的电脑上运行 `scripts/new-key.sh`，它会生成签名密钥并存进仓库的 Secrets。请把密钥文件和密码一起备份好，以后更新应用必须用同一个密钥。

之后每次发布，先增加 `app/build.gradle.kts` 里的 `versionCode` 和 `versionName`，再推送标签，例如 `v0.5.0`。工作流会签名并发布 APK。

## 许可证

[MIT](LICENSE)。EasyTier 使用 [LGPL v3](app/src/main/assets/licenses/EasyTier-LICENSE.txt)，见[说明](app/src/main/assets/licenses/NOTICE.txt)。
