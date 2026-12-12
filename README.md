# 妙享连接 · MiConnectFilter

[中文](#中文) | [English](#english)

## 中文

LSPosed（Zygote）模块，过滤小米耳机「妙享连接」发现弹窗：只放行白名单里的耳机，其它小米耳机的弹窗一律拦截。在 KernelSU + LSPosed 环境下、澎湃 OS 3 / Android 16 与澎湃 OS 4 / Android 17 均实测可用。

包名：`io.github.wang2035.miconnectfilter`（v1.20 起由 com.miconnect.filter 改名，以满足 LSPosed 仓库的包名归属要求；旧包名版本需卸载后重装，白名单需重新添加。）

### 功能

- **严格执行白名单（默认且写死，无开关）**：弹窗场景下，只要是小米系耳机、不在白名单，不管配没配对都拦截；白名单内照常弹窗。
- **临时放行**：设置页一键暂停拦截 1 / 3 / 5 分钟（最长 5 分钟），到期自动恢复，方便配对新设备。
- **名称同步**：读取系统蓝牙别名，在系统里给耳机改过名后，白名单里的名称会自动更新。
- **弹窗背景**：可给全部设备或某台耳机单独设置弹窗卡片背景，支持照片、动态图（GIF / 动态 WebP）、动态照片与视频（在本应用内按原帧率抽帧后送到弹窗播放）；播放模式（循环 / 播一次停在最后一帧 / 往返）、播放速度、显示区域都可调，背景设置里可按当前设置直接播放预览。
- **弹窗字体颜色**：每张背景单独设置——系统（跟随系统深色/浅色模式）/ 白字 / 黑字三档，只对贴了该背景的弹窗生效，配合背景图保证文字看得清。
- **断联电量显示**：耳机断开后，左/右/盒三值电量在四处补显示并在补的值后标「断」——通知栏耳机通知卡、设备融合中心、小米耳机 app、设置耳机详情页；单耳或充电盒单独断开时缺位照常补，本轮连接没连上的部位不补旧值。可在设置页开关（「断联电量显示」总开关，与「全断联时保留电量」——全部断开后四处是否仍显示）。
- **检查更新**：打开应用时自动查 GitHub 最新 Release，有新版才弹窗；设置页也可手动检查。
- **诊断日志**：可开关；关着时模块零日志输出。开着时记录每个弹窗事件的进程、入口、设备 MAC、判定与原因，可在设置页查看/清除/导出。
- **不禁用 MiLink、不停服务、不做全局通知拦截**：只在目标进程内逐条判定带设备信息的弹窗与通知。

### 环境要求

- Android 16 / 澎湃 OS 3、Android 17 / 澎湃 OS 4（均实测）。框架需支持 libxposed API 102 与 Android 17（如 LSPosed 2.x / Vector 2.1+）
- KernelSU（或其它 Root 方案）+ LSPosed 2.x（libxposed API 101+）

### 使用

1. 安装 APK，在 LSPosed 中启用模块，作用域用「推荐」全选（6 个，其中小米耳机 app 与设置为可选，勾了才有对应位置的断联电量显示；不勾不启用、无残留）。
2. 点设置页「重启作用域应用」，或直接重启手机。
3. 在设置页把**自己的耳机先加进白名单**（可从已配对列表添加），否则严格模式会连自家耳机的开盖弹窗一起拦。
4. 需要配对新耳机时，用「临时放行」暂停拦截几分钟。

### 配置是怎么送达系统进程的

蓝牙域系统进程被 SELinux 挡住、读不到 `/data/local/tmp` 的配置文件，因此配置走三路冗余：文件 + 广播直发（`ConfigBus`）+ 进程启动时主动拉取，并落盘到各目标应用的私有目录缓存；改设置靠广播实时推送，进程拿到配置后不再周期重拉（省电），改设置不必重启进程。

### 构建

手动工具链（kotlinc + aapt2 + d8 + apksigner），见 `build.sh`。核心判定逻辑有 JVM 单测：`test/FilterCoreTest.kt`。

### 下载

到 [Releases](https://github.com/Wang2035/MiConnectFilter/releases) 下载最新 APK。

---

## English

An LSPosed (Zygote) module that filters Xiaomi earbuds' "Mi Connect" fast-pair popups: only whitelisted earbuds may pop up; every other Xiaomi earbud's popup is blocked. Tested on HyperOS 3 / Android 16 and HyperOS 4 / Android 17 with KernelSU + LSPosed.

Package: `io.github.wang2035.miconnectfilter` (renamed from com.miconnect.filter in v1.20 to meet the LSPosed repository's package-ownership rules; uninstall the old package first, then re-add your whitelist.)

### Features

- **Strict whitelist, always on (hard-coded, no toggle)**: in a popup context, any Xiaomi earbud that is not whitelisted gets blocked — paired or not. Whitelisted devices pop up as usual.
- **Temporary bypass**: pause blocking for 1 / 3 / 5 minutes (5 max) from the settings page to pair a new device; it resumes automatically.
- **Name sync**: reads the system Bluetooth alias, so renamed earbuds get their new name in the whitelist automatically.
- **Popup background**: set a card background for all devices or per earbud — photos, animated images (GIF / animated WebP), motion photos and videos (videos are frame-extracted at their native frame rate inside the app, then played in the popup); play mode (loop / once, stop on last frame / ping-pong), speed and crop region are adjustable, and the settings sheet can play a live preview with the current settings.
- **Popup font color**: set per background — System (follows the system dark/light mode) / white / black; applies only to popups showing that background, so text stays readable.
- **Disconnect battery display**: after the earbuds disconnect, the left / right / case battery levels are filled in and marked with 「断」 in four places — the notification-center headset card, the device fusion center, the Xiaomi earbuds app, and the earbud detail page in Settings; when a single bud or the case disconnects on its own the missing value is filled in, while a part that never connected in the current session is not filled with a stale value. Toggleable in settings ("Disconnect battery display" master switch, and "Keep on full disconnect" for whether all four places keep showing after a full disconnect).
- **Update check**: on launch the app checks the latest GitHub Release and only pops up when a newer version exists; a manual check is available in settings.
- **Diagnostic logging**: optional; when off, the module emits no logs at all. When on, every popup event is recorded with process, entry point, device MAC, decision and reason, viewable / clearable / exportable in the settings page.
- **No MiLink disabling, no service killing, no global notification blocking**: decisions are made per popup/notification carrying device info, inside the target processes only.

### Requirements

- Android 16 / HyperOS 3 and Android 17 / HyperOS 4 (both tested). The framework must support libxposed API 102 on Android 17 (e.g. LSPosed 2.x / Vector 2.1+)
- KernelSU (or another root solution) + LSPosed 2.x (libxposed API 101+)

### Usage

1. Install the APK, enable the module in LSPosed, and select all recommended scope apps (6; the Xiaomi earbuds app and Settings are optional — their disconnect-battery display only works when checked, and nothing is left behind when unchecked).
2. Tap "Restart scope apps" in settings, or reboot the phone.
3. **Add your own earbuds to the whitelist first** (you can pick from paired devices) — strict mode otherwise blocks their lid-open popup too.
4. Use the temporary bypass when pairing a new device.

### How config reaches system processes

Bluetooth-domain system processes cannot read the config file in `/data/local/tmp` (SELinux), so config is delivered redundantly: file + direct broadcast (`ConfigBus`) + an active pull at process start, cached in each target app's private directory; changes are pushed live by broadcast and a process that already holds its config does not re-pull periodically (power saving), so settings take effect without restarts.

### Build

Manual toolchain (kotlinc + aapt2 + d8 + apksigner), see `build.sh`. The core decision logic has JVM unit tests: `test/FilterCoreTest.kt`.

### Download

Get the latest APK from [Releases](https://github.com/Wang2035/MiConnectFilter/releases).
