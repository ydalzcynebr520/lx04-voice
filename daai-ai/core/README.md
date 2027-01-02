# 大爱AI 核心

`com.lx04.ai` 核心的架构、配置模型、语音链路、连续对话与记忆、健康恢复、构建测试及已知限制。

## 架构概览

大爱AI 核心采用 native-first 设计：优先挂接原厂小爱的唤醒、识别、界面与 TTS 播报链路，仅在需要时请求外部模型并执行受控工具。核心由前台 `BridgeService` 承载，通过 `CfgProvider` 暴露配置与诊断接口，由同签名设置页负责编辑，并可通过 ADB 控制启停与查询状态。

```text
麦克风/原厂语音 → AsrParser/AsrSemantic → BridgeService 会话状态机
                                        ├─ AiClientLite（OpenAI/Magpie/Anthropic/Gemini 协议）
                                        ├─ AiTools/WebSearchTool/McpClient（受控工具与预算）
                                        ├─ ReplyPlayback / SafeAudio / 原厂 TTS
                                        ├─ TurnCommit / ChatLog（有界问答记忆）
                                        ├─ Reminders / TimedWork（提醒延后与事务）
                                        └─ CfgProvider（配置读写与状态查询）
```

## 源码模块

| 模块 | 职责 |
| --- | --- |
| `BridgeService.java` | 前台服务、生命周期、语音事件协调、会话状态机、播报与恢复 |
| `Cfg.java`、`CfgProvider.java`、`CredentialStore.java` | 配置模型、白名单读写、凭据安全存储与 Provider 访问控制 |
| `ControlReceiver.java`、`CallerSecurity.java` | 受 `INJECT_EVENTS` 保护的控制广播、调用方权限校验 |
| `AsrParser.java`、`AsrSemantic.java` | 原厂识别结果解析与语义判断（包括追问、换话题、退下等） |
| `AiClientLite.java`、`McpClient.java`、`WebSearchTool.java`、`AiTools.java`、`ToolBudget.java` | 模型协议客户端、MCP、搜索与工具执行预算 |
| `TurnCommit.java`、`ChatLog.java`、`TurnTrace.java` | 播报确认后的记忆提交、有界历史与最近一轮诊断 |
| `ReplyPlayback.java`、`SafeAudio.java`、`SpokenText.java` | TTS 播报、静音/音频安全处理与文本规范化 |
| `Reminders.java`、`ReminderReceiver.java`、`TimedWork.java` | 提醒事务、延后调度与定时任务 |
| `PcMic.java`、`MicGate.java` | 电脑占用麦克风检测、让出判定与旧版本兼容 |
| `RootBridge.java`、`AdbClient.java`、`XiaomiBridge.java`、`BluetoothBridge.java`、`NeteaseBridge.java`、`VideoBridge.java` | 设备系统服务、广播与受控外部能力桥接 |
| `IdleGuard.java`、`DuraSpeed.java`、`ScreenSchedule.java`、`BootReceiver.java` | 空闲保护、性能/屏幕调度与开机初始化 |

## 配置模型

配置由 `CfgProvider` 管理，设置页与核心同签名访问；`setConfig` 只接受白名单字段，逐项应用后更新 `revision`，核心核对后标记 `applied`。

| 类别 | 字段示例 | 说明 |
| --- | --- | --- |
| 服务与模型 | `protocol`、`baseUrl`、`model`、`apiKey`、`maxTokens`、`temperature`、`systemPrompt` | `protocol` 支持 `openai`、`magpie`、`anthropic`、`gemini`；凭据写入 `CredentialStore`。 |
| 行为 | `enabled`、`continuous`、`continuousSeconds`、`aiTimeoutSec`、`tools` | 拦截开关、连续对话与超时、工具总开关。 |
| 记忆 | `historyScope`、`maxTokens` 与记忆上限 | 问答记忆按会话/作用域隔离，并有轮数与字节上限。 |
| MCP 与 PC | `mcpEnabled`、`mcpUrl`、`mcpToken` | 默认关闭，仅暴露受控查询；令牌加密保存。 |
| 设备调度 | `autoCleanEnabled`、`autoCleanIdleSeconds`、`screenScheduleEnabled`、`screenStandbyStartMinute`、`screenSleepStartMinute` | 自动清理、屏幕待机/休眠计划。 |

读取配置时凭据字段不会直接返回明文；设置页保存后核心回读并核对 `revision` 与 `appliedRevision`。

## 语音与连续对话

1. 原厂唤醒与识别触发后，`AsrParser` 解析识别结果并区分普通请求、追问回答、换话题、结束对话等意图。
2. `BridgeService` 根据 `enabled`、电脑占用与当前会话状态决定是否接管：电脑占用或未知时延迟处理，避免抢占麦克风。
3. 请求外部模型时使用 OpenAI/Magpie/Anthropic/Gemini 兼容协议；流式解析带超时与取消，失败时保留原因供 `lastTurnReason` 展示。
4. 播报优先走原厂 TTS；播报确认完成后才提交本轮问答记忆，避免失败轮次污染历史。模型/工具链耗时较长时持续刷新原厂“深度思考中”占位（低于 8 秒自动收起窗口），覆盖到 `aiTimeoutSec` 对应的超时上限；若思考期间原厂悬浮窗仍被关闭，则取消本轮后台请求，避免无界面继续运行。
5. 连续对话等待追问期间：
   - “换个话题”或“重新开始”：清空当前问答并继续聆听。
   - “退下”或“停止对话”：结束本次连续会话，保留已保存记忆。
   - 超时（`continuousSeconds`）后自动结束会话。

## 记忆与提醒

- **问答记忆**：`ChatLog`/`TurnCommit` 保存最近成功播报的问答，最多 6 轮，总量受 `historyMaxBytes`（默认 64 KiB）约束；旧记录按先进先出淘汰。
- **清空记忆**：`content call --uri content://com.lx04.ai.cfg --method clearHistory` 只清空问答记忆，不影响提醒、配置和正在进行的播报。
- **提醒事务**：提醒创建/延后/恢复采用事务式处理；电脑占用或状态未知时尝试延后并记录 `restorePending`，确认释放后恢复调度。
- **诊断**：`lastTurn` 记录模型/播报/总耗时与结束原因，`lastTurnOk` 与 `lastTurnReason` 供兼容控制端展示。

## 麦克风让出与恢复

- `PcMic` 通过 `content://com.lx04.mic.status/held` 读取 `held`：
  - `held=true`：电脑已接管，阻止新唤醒/识别/追问/播报并延迟提醒。
  - `held=false`：电脑已释放，恢复监听与原厂调度。
  - 未知：保持上次已知占用状态并阻止新会话，连续未知不会误恢复。
- 版本码低于 `10000` 的旧麦克风包没有状态 Provider 时走兼容读取分支（检查 `mivpm`、采集进程与灵动球窗口）。
- 恢复失败时 `restorePending` 保持为真并在后续检查中重试。

## 状态与控制接口

```powershell
adb -s <device-ip>:5555 shell content call --uri content://com.lx04.ai.cfg --method ping
adb -s <device-ip>:5555 shell content call --uri content://com.lx04.ai.cfg --method getStatus
adb -s <device-ip>:5555 shell content call --uri content://com.lx04.ai.cfg --method getConfig
adb -s <device-ip>:5555 shell content call --uri content://com.lx04.ai.cfg --method clearHistory
```

- `ping` 返回核心服务版本 `1.0.0` 与存活状态。
- `getStatus` 返回 `enabled`、`running`、`rootOk`、`labOk`、`applied`、`revision`、`restorePending`、最近一轮、记忆用量等。
- 控制广播：`com.lx04.ai.action.START` / `STOP` / `RELOAD` / `SIMULATE_ASR` 等，由 `ControlReceiver` 校验权限后执行。

## 构建与测试

```powershell
# 未签名编译验证（包含 MicGateSelfTest 与 VoiceRegression）
.\build-offline.ps1 -Unsigned

# 正式签名构建（口令经环境变量提供，密钥不入库）
.\build-offline.ps1 -JavaHome <JDK17> -SdkRoot <AndroidSdk> -KeyStore <keystore>
```

- 构建脚本使用 JDK 17、Android SDK 36/Build Tools 36.x，不依赖 Gradle 插件；从两个 `build.gradle.kts` 读取版本 `1.0.0`/`10000`，并校验包名与产物命名。
- 纯逻辑自检包括 `MicGateSelfTest`、语音解析与记忆/配置规则测试；发布前核对签名者 SHA-256、APK badging 与自检退出码。
- 端到端验证需真机：安装核心与设置页、配置服务地址与凭据、启动核心、检查 `getStatus`、测试连续对话/追问/记忆/清空与电脑占用让出恢复。

## 诊断与安全

- 模型 API Key 与 MCP Token 使用 `CredentialStore` 保存，日志与状态中隐藏或脱敏。
- `ControlReceiver` 需要 `INJECT_EVENTS` 权限；`CfgProvider` 限制调用方为核心自身、同签名设置应用、root、shell 与 system。
- 不要公开分享未脱敏的 `getConfig`/`getStatus`、模型服务地址或对话内容；详见 [安全说明](../SECURITY.md)。

## 已知限制

- 语音链路依赖 LX04 Android 8.1 的原厂服务与 `INJECT_EVENTS` 权限；不同 ROM/系统服务版本可能需要适配。
- 外部模型、搜索与 MCP 的可用性取决于用户配置的服务；核心不内置任何公共凭据。
- 连续对话、记忆提交、提醒延后与电脑占用恢复涉及真实语音交互，离线测试不能替代真机回归。
- 设计参考了 open-speaker-llm 的公开经验，未包含其上游源码、固件或私有资料；许可说明见 [NOTICE](../NOTICE) 与 [LICENSES](../LICENSES/)。
