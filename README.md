# DraARL-PoC（轻量公网对讲终端）

面向 **中国移动 和对讲 D11**（Android 6.0 / MT6737M / 1GB RAM / 2.4 英寸 240×320 QVGA 触屏 + 侧边 PTT 实体键）及同类低版本小屏 PoC 机器设计的极简 DraARL 客户端。

与完整版 `DraARL-Android`（Compose + 高德地图 + JWT 幽灵多收）不同，本子项目采用**普通物理设备接入模型**（与 `DraARL-Box32` 保持一致）：

- **极简依赖**：纯 Android Framework View/XML + 纯 Java Opus（`Concentus 1.0.2`），**零 AndroidX / 零 Compose / 零地图 / 零 NDK**，`minSdk 21`（兼容 Android 5.0–15）。
- **普通设备协议**：`/api/device/pre-check` → `/request-code`（6 位动态码绑定）→ `/confirm-bind` → `/device/access-points/token` & `/access-points` → 标准 `DraARLv1` UDP（`Type=2` 心跳、`Type=4` 文本、`Type=5` Opus 16kHz 语音），天然支持服务端路线 B 热升级快照无感存活。
- **双模操作 & 按键学习**：同时兼容触屏与方向键（DPAD）焦点导航；内置常见厂商 PTT 广播与键值识别，并在「设置与按键」中提供 **PTT 按键学习**，可实机抓取 D11 侧键 `KeyCode` / `ScanCode` / 广播 Action。
- **分辨率自适应**：通过 `DisplayProfile` 按屏幕短边像素等比缩放，避免低配机 ROM `density` 不规范导致截断：

| 档位 | 短边像素 | 典型机型 |
| --- | --- | --- |
| `MICRO` | `≤ 200px` | 128×160、160×128、176×220 非触屏小屏对讲机 |
| `COMPACT` | `201..360px` | **和对讲 D11（240×320 / 320×240 QVGA）**、240×240 |
| `STANDARD` | `> 360px` | 480×854 及常规智能手机 |

## 构建与测试

```powershell
$env:JAVA_HOME = 'D:\env\jdk-21.0.13+9'
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease
```

输出位于 `app/build/outputs/apk/debug/` 与 `app/build/outputs/apk/release/`。

## D11 实机调试步骤

1. `adb install -r app/build/outputs/apk/debug/app-debug.apk`
2. 首次启动授予录音权限，屏幕自动显示 6 位动态绑定码，在平台后台绑定即可上线。
3. 打开「设置与按键 → PTT 按键学习」，按下 D11 侧边物理 PTT 键记录实际 `KeyCode`（或填入厂商广播 Action），保存后即可息屏/前台一键对讲。

> 说明：当前默认上报 `DevModel = 0`（通用普通设备），服务端无需改动即可接入；后续如需在后台/统计中区分“安卓 PoC 终端”，可在 `DraARL-Server` 增加专用物理型号常量并同步修改 `DraarlProtocol.DEFAULT_DEV_MODEL`。
