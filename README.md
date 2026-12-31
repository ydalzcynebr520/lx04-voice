# LX04 Voice

LX04 语音交互组合项目，将设备端 Android 应用、Windows 桥接与管理中心放在同一个仓库中，便于统一阅读、构建和版本管理。各子项目保持独立入口与发布文件，组合仓库不改变它们原有的运行边界。

## 组成

| 目录 | 平台 | 作用 |
| --- | --- | --- |
| `lx04-mic/` | Android 8.1 | 按需麦克风采集、悬浮球、状态 Provider 与控制广播 |
| `daai-ai/` | Android 8.1 | 大爱AI 核心与同签名设置页：语音分流、连续对话、记忆、外部模型与工具 |
| `mic-bridge/` | Windows x64 | 按需麦克风桥接：UDP HMAC 控制、Core Audio 监听、蓝牙 RFCOMM/ADPCM 与 WASAPI 输出 |
| `manager-winui/` | Windows x64 | WinUI 3 管理中心：设备、麦克风、桥接、配置、APK 安装与状态诊断 |

## 协作关系

- `manager-winui` 通过 ADB 管理设备并启动或安装 `lx04-mic`、`daai-ai`，同时管理本机 `mic-bridge`。
- `mic-bridge` 监听 VB-CABLE 的 `CABLE Output` 录音端点，通过带 HMAC 认证的 UDP 控制与蓝牙 RFCOMM 链路触发设备端按需采集与音频回传。
- `lx04-mic` 提供 `content://com.lx04.mic.status/held` 状态；`daai-ai` 读取该状态，在电脑占用麦克风时暂停唤醒/识别/播报，释放后恢复。
- 各子项目通过设备协议和同一配置/目录布局协作；`manager-winui` 的发布目录位于其自身 `pc/artifacts/` 下，默认由程序位置推导项目根目录。

## 构建与测试

在仓库根目录分别执行各子项目脚本：

```powershell
# Android 应用自检
.\lx04-mic\build.ps1 -TestOnly

# Windows 桥接：原生测试、安装器测试与 Python 测试
.\mic-bridge\build.ps1 -TestOnly

# WinUI 管理中心：构建并运行完整测试（需要 Visual Studio C++ x64、Windows SDK、NuGet 缓存）
.\manager-winui\build.ps1 -Test

# 大爱AI：未签名编译与自检（需 JDK 17 与 Android SDK 36）
.\daai-ai\build-offline.ps1 -Unsigned -SdkRoot <AndroidSdk> -JavaHome <JDK17>
```

默认设备序列号与示例地址均为保留占位值（如 `192.0.2.10:5555`），请在自己的环境中通过设置页或命令行参数改为实际设备地址。仓库不包含签名密钥、APK 成品或真实登录数据。

## 子项目文档

- [lx04-mic](lx04-mic/README.md)
- [daai-ai](daai-ai/README.md) · [核心说明](daai-ai/core/README.md) · [安全说明](daai-ai/SECURITY.md)
- [mic-bridge](mic-bridge/README.md)
- [manager-winui](manager-winui/README.md)

## 许可证

除子目录内另有声明外，本项目采用 MIT 许可，见 [LICENSE](LICENSE)。各子项目的许可证与第三方声明保留在对应目录中（`LICENSE`、`NOTICE`、`LICENSES/`）。
