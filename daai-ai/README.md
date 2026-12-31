# 大爱AI

LX04 可选语音增强组件，包含核心应用（`com.lx04.ai`）与同签名设置页（`com.lx04.ai.settings`）。核心挂接原厂小爱的唤醒、识别与播报链路，在需要时调用用户配置的模型服务并执行受控工具。

## 组件

| 组件 | 包名 | 版本 | 作用 |
| --- | --- | --- | --- |
| 大爱AI 核心 | `com.lx04.ai` | 1.0.0（`versionCode=10000`） | 后台前台服务、配置 Provider、语音分流、连续对话、记忆、TTS 与工具调用 |
| 大爱AI 设置页 | `com.lx04.ai.settings` | 1.0.0（`versionCode=10000`） | 配置模型服务、凭据、行为开关与查看基础状态 |

## 环境与构建

需要 JDK 17、Android SDK 36、Build Tools 36.x；无需 Gradle 插件，使用 `build-offline.ps1`。正式签名需要仓库外 keystore 与口令环境变量；未签名构建只用于编译检查，不生成可安装 APK。

```powershell
# 未签名编译验证
.\build-offline.ps1 -Unsigned

# 正式签名（口令仅通过环境变量传入，不写入仓库）
.\build-offline.ps1 -JavaHome <JDK17> -SdkRoot <AndroidSdk> -KeyStore <keystore>
```

脚本从 `core/app/build.gradle.kts`、`settings/app/build.gradle.kts` 读取版本（均为 `1.0.0`/`10000`），校验签名者 SHA-256、APK badging 与自检结果，再发布 `artifacts/daai-ai-core-v1.0.0.apk` 与 `artifacts/daai-ai-settings-v1.0.0.apk`。仓库默认不保存 APK 与签名密钥。

## 安装与首次配置

安装前请先构建或准备已签名的 APK：

```powershell
adb -s <device-ip>:5555 install -r .\artifacts\daai-ai-core-v1.0.0.apk
adb -s <device-ip>:5555 install -r .\artifacts\daai-ai-settings-v1.0.0.apk
adb -s <device-ip>:5555 shell content call --uri content://com.lx04.ai.cfg --method start
```

1. 在 LX04 打开“大爱AI 设置”应用。
2. 填写自己的 HTTPS 服务地址、模型名、API Key 与系统提示词（如需要）。
3. 按需调整连续对话、记忆、语音分流、提醒、工具与 MCP 选项；MCP 默认关闭。
4. 保存设置；设置页同签名访问核心 Provider，白名单字段逐项提交并回读。
5. 执行 `getStatus`，确认 `enabled=true`、`running=true`、`rootOk=true`、`labOk=true` 且 `applied=true`、`revision` 已更新。

## 运行状态与诊断

```powershell
adb -s <device-ip>:5555 shell content call --uri content://com.lx04.ai.cfg --method ping
adb -s <device-ip>:5555 shell content call --uri content://com.lx04.ai.cfg --method getStatus
```

- `getStatus` 包含运行状态、root/实验模式、最近一轮（`lastTurn`、`lastTurnOk`、`lastTurnReason`）、记忆用量（`historyTurns`、`historyBytes`、`historyMaxBytes`）、`restorePending` 等字段。
- 连续对话在等待追问时支持“换个话题/重新开始”清空当前问答继续聆听，“退下/停止对话”结束会话但保留记忆；播报确认后保存问答，最多 6 轮且受 `historyMaxBytes` 限制。
- `clearHistory` 只清空问答记忆，不影响提醒、配置和正在进行的播报。

## 麦克风协作

- 大爱AI 通过同设备麦克风状态 Provider `content://com.lx04.mic.status/held` 查询麦克风是否被电脑占用（`held=true|false`）；Provider 不存在时使用兼容读取分支。
- 电脑占用或状态未知时，大爱AI 暂停唤醒、识别、追问与播报并尝试延后提醒；确认释放后恢复。具体实现见 [core/README.md](core/README.md)。

## 文档与安全

- [核心说明](core/README.md) · [安全说明](SECURITY.md)
- 模型请求、联网搜索与工具调用会把授权范围内的数据发送到用户配置的服务；请使用可信 HTTPS 服务并保护凭据。
- 控制广播要求 `INJECT_EVENTS` 权限；配置 Provider 仅允许核心自身、同签名设置应用、root、shell 与 system 访问。
- 项目根目录采用 MIT 许可，见 [LICENSE](../LICENSE)；第三方声明与许可证原文见 [NOTICE](NOTICE) 与 [LICENSES](LICENSES/)。
- 真机语音链路、唤醒/播报恢复、模型服务连通性与不同 ROM 差异需在真机上回归验证。
