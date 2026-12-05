# 键盘（Lite KeyButton）

极致轻量的安卓悬浮物理键盘。包名 `com.lite.keybutton`，应用名「键盘」。
通过 **Shizuku + /dev/uhid** 创建真实 USB HID 键盘设备，悬浮球唤起全键位键盘，
每个键一对一模拟物理按键，支持长按保持、多键同按、自定义键位与自定义背景。

## 下载

最新安装包见 [Releases](https://github.com/skyyanwu/keybutton/releases/latest)：

- 当前版本 `v1.9.0`（含蓝牙键鼠模式）
- 直链：`https://github.com/skyyanwu/keybutton/releases/download/v1.9.0/keybutton-v1.9.0.apk`
- 要求 Android 8.0 (API 26) 及以上，arm64-v8a

## 功能特性

- **真实 HID 键盘**：经 Shizuku 以 shell 身份常驻运行 native 守护进程，在内核创建真实
  USB HID 键盘设备，按键事件与实体键盘完全一致（含系统级自动重复）。
- **完整键位**：Esc / F1-F12 / 数字行 / QWERTY / ASDF / ZXCV / 方向键 /
  Ctrl / Alt / Win / 空格 / Tab / Caps / Enter / Backspace / Del。
- **长按保持**：按下即保持，松手抬起，由系统自动重复（退格长按连续删除）。
- **多键同按**：HID 报告同时容纳最多 6 个按键，先按的不会被后按的打断。
- **悬浮球**：常驻桌面、可拖动且锁定在屏幕内；点按后悬浮球隐藏、键盘弹出，
  点键盘上的 ✕ 关闭后悬浮球自动恢复。
- **横竖屏自适应**：切换横竖屏后按相对位置还原悬浮球，不会被挤出屏幕。
- **可换图标**：内置 6 个预设 emoji，也可上传任意图片（自动裁圆）作为悬浮球图标。
- **键盘尺寸**：宽度 240–480dp、高度 70%–140% 独立调节，可一键恢复默认。
- **键盘背景**：可上传图片，按键盘比例中心裁剪后铺在键盘底层；黑色遮罩深浅 0–100% 可调。
- **自定义键位**：主界面「编辑键位」可把任意按键重新映射成任意动作。
- **鼠标悬浮窗（独立模块）**：主界面「鼠标悬浮窗」区块单独启停，拥有自己的前台服务、
  自己的悬浮球（🖱），与键盘悬浮球互不影响。触摸板支持：拖动移光标、单击左键、
  双击 / 双指轻点右键、长按后拖动=按住左键、双指上下滑=滚轮；经 Shizuku 常驻
  `libvmouse.so`，在 /dev/uhid 创建真实 HID 鼠标。鼠标悬浮球可换 6 个预设 emoji，
  也可上传自定义图片（自动圆形裁剪）；触摸板宽 180–480dp、高 110–360dp 可调，
  松手即时生效，支持一键恢复默认（280×170dp）。
- **蓝牙模式（本机当键鼠用）**：开启后本机变成一块标准蓝牙键盘 + 鼠标，直接给另一台
  设备（电脑 / 平板 / 电视）打字和移动光标，对端不需要安装任何软件。基于 **BLE HID over
  GATT（HOGP）** 自建 GATT Server，广播 `0x1812` HID 服务；主机连上并订阅 Report 特征后，
  键盘报告（8 字节）与鼠标报告（4 字节）经 notify 实时送达。由常驻前台服务承载，
  切后台不断连；关闭时先松开全部按键再断开，避免主机端按键卡住。
- **权限最小化**：键盘 / 鼠标仍只要悬浮窗权限 + Shizuku 授权（二者复用同一份）；
  蓝牙模式额外需要「附近设备（蓝牙）」权限，且**只有点开蓝牙模式时才会申请**，不开就不需要。

## 目录结构

```
keybutton/
├── app/
│   ├── build.gradle.kts            # 应用配置（AGP 8.4.2 / Kotlin 1.9.24 / NDK arm64）
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/lite/keybutton/
│       │   ├── MainActivity.kt     # 主界面：权限引导、悬浮球图标/尺寸/背景、键位入口
│       │   ├── FloatService.kt     # 悬浮球 + 悬浮键盘（前台服务）
│       │   ├── KeyInjector.kt      # HID 注入核心：启动 vkbd 守护进程
│       │   ├── KeyMapActivity.kt   # 自定义键位编辑页
│       │   ├── ShizukuHelper.kt    # Shizuku 连接与授权
│       │   ├── bt/                 # 蓝牙模式子模块（BLE HID 外设）
│       │   │   ├── BtHidService.kt # 前台服务：承载广播与 GATT，保活
│       │   │   ├── BtHidServer.kt  # GATT Server：HID 服务/报告描述符/读写字处理
│       │   │   └── BtHidManager.kt # 报告组装：键盘按键集合、鼠标位移合批
│       │   └── mouse/              # 鼠标悬浮窗子模块（独立服务）
│       │       ├── MousePadService.kt  # 鼠标悬浮球 + 触摸板（前台服务）
│       │       ├── MouseInjector.kt    # HID 鼠标注入：启动 vmouse 守护进程
│       │       └── TouchpadView.kt     # 触摸板手势面
│       ├── jniLibs/arm64-v8a/libvkbd.so   # native HID 守护进程产物
│       ├── jniLibs/arm64-v8a/libvmouse.so # native HID 鼠标守护进程产物
│       └── res/                    # 布局 / 样式 / 图标 / drawable
├── vkbd.c                          # native HID 键盘守护进程源码（uhid）
├── vmouse.c                        # native HID 鼠标守护进程源码（uhid）
├── keystore/                       # 签名密钥目录（需自备，不随仓库提供）
└── README.md
```

## 构建

前置：JDK 17、Android SDK (API 34)、NDK 27、Gradle 8.7。

```bash
export ANDROID_HOME=$HOME/android-sdk
export JAVA_HOME=$HOME/tools/jdk17

# 1) 编译 native 守护进程（arm64）
$ANDROID_HOME/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang \
    -O2 -static -o app/src/main/jniLibs/arm64-v8a/libvkbd.so vkbd.c
$ANDROID_HOME/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang \
    -O2 -static -o app/src/main/jniLibs/arm64-v8a/libvmouse.so vmouse.c

# 2) 构建 release APK
./gradlew assembleRelease

# 3) 签名（使用你自己的 keystore）
$ANDROID_HOME/build-tools/34.0.0/apksigner sign \
  --ks keystore/release.keystore --ks-key-alias <your-alias> \
  --ks-pass pass:<your-store-password> --key-pass pass:<your-key-password> \
  --v2-signing-enabled true --v3-signing-enabled true \
  --out 键盘.apk app/build/outputs/apk/release/app-release-unsigned.apk
```

## 使用

1. 安装后打开，开启「显示在其他应用上层」权限。
2. 激活 Shizuku（adb 或无线调试），回到应用点「授权」。
3. 点「启动悬浮按钮」，桌面出现悬浮球。
4. 点悬浮球：悬浮球隐藏、键盘弹出；点键盘上的 ✕ 关闭，悬浮球恢复。
5. 主界面可自定义悬浮球图标（emoji 或上传图片）、键盘尺寸、键盘背景与键位映射。
6. 蓝牙：主界面「蓝牙模式」点「开启蓝牙模式」→ 手机开始广播，名字是「键盘 蓝牙键鼠」。
   在电脑「蓝牙 → 添加设备」里连它，连上后回到本机点悬浮球、照常用键盘和触摸板，
   按键与光标就发到电脑上。点「关闭蓝牙模式」恢复本机注入。
   注意：开启期间键鼠输入只发往对端；对端需支持 BLE HID（Windows 10+/macOS/Linux）。
7. 鼠标：主界面「鼠标悬浮窗」点「启动鼠标悬浮球」，桌面出现 🖱 悬浮球（与键盘球独立）。
   点球 → 触摸板弹出、球隐藏；点触摸板右上角 ✕ → 面板收起、球恢复。
   触摸板内拖动移光标 / 单击左键 / 双击或双指轻点右键 / 长按拖动=按住左键 / 双指上下滑=滚轮。
   点「停止鼠标悬浮球」可单独关掉鼠标，键盘不受影响（反之亦然）。

## 技术原理

- **HID over uhid**：`vkbd.c` 打开 `/dev/uhid`，按 USB HID 规范上报键盘描述符，
  内核即识别为一块真实键盘。
- **协议**：stdin 每行
  - `dn mod key`：按下并保持（mod=修饰键掩码，key=HID usage）
  - `up key`：松开指定键
  - `up`：松开全部
- **多键**：守护进程维护最多 6 个已按键集合，每次按键重算 HID 报告。
- **Shizuku provider**：authority `${applicationId}.shizuku`，保护权限
  `INTERACT_ACROSS_USERS_FULL`（shell uid 持有，不能用 API_V23 签名权限）。
- **横竖屏适配**：拖动结束时同时保存绝对坐标与相对比例；切屏后按比例还原并钳制在屏内。

## 蓝牙模式技术要点

- **为什么不用 `BluetoothHidDevice`**：它是 `@SystemApi`，调用链要求
  `BLUETOOTH_PRIVILEGED`（platform 签名的特权应用才持有）。普通应用即使拿到 Shizuku
  （shell uid）也拿不到该权限，所以走 BLE GATT 自建 HID 外设这条路。
- **GATT 结构**：HID 服务 `0x1812` 内含
  - `0x2A4A` HID Information（bcdHID 0x0111 / 可连接）
  - `0x2A4B` Report Map（键盘 + 鼠标复合描述符，共 101 字节）
  - `0x2A4C` HID Control Point、`0x2A4E` Protocol Mode
  - `0x2A4D` Report ×2（Report Reference 区分：1=键盘 8 字节，2=鼠标 4 字节），
    每个都带 CCCD `0x2902`
- **报告格式**：键盘 `[修饰位, 0, key1..key6]`；鼠标 `[按键位, dx, dy, wheel]`，
  位移按 `±127` 截断、10ms 合并上报（对齐 BLE connection interval）。
- **广播**：`ADVERTISE_MODE_LOW_LATENCY` + HID 服务 UUID + 设备名；为让主机列表显示
  「键盘 蓝牙键鼠」，启动时临时改蓝牙名，关闭时还原原设备名。

## 鼠标协议（vmouse.c stdin，每行一条）

- `mv dx dy`：相对移动光标
- `btn mask`：按下并保持（1 左 / 2 右 / 4 中）
- `up`：松开全部按键
- `click mask`：瞬时点击
- `down mask` / `whl delta`：按住 / 滚轮

`MouseInjector` 内部有运动合批泵线程，把高频 mv 合并成低延迟上报；协议常量与
`TouchpadView` 手势解耦，改灵敏度只需调 `move_gain`（默认 2.0）。

## 版本

- 当前 versionCode 26 / versionName 1.9.0（新增蓝牙模式：本机作为 BLE HID 蓝牙键盘 + 鼠标，供另一台设备使用）
