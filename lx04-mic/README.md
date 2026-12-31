# lx04-mic

小爱触屏音箱 LX04（Android 8.1，已 root）的按需蓝牙麦克风应用（`com.lx04.mic`）：电脑应用使用 `CABLE Output` 麦克风时通过 UDP 认证请求接管，采集并处理音频后经蓝牙 RFCOMM 回传电脑。

## 目录结构

| 路径 | 职责 |
| --- | --- |
| `AndroidManifest.xml` | 包名、版本 `1.0.0`（`versionCode=10000`）、组件与权限声明 |
| `src/com/lx04/mic/MicService.java` | 前台服务、采集生命周期、`tinycap`/`mivpm`/防火墙协作、提示音与灵动球调度 |
| `src/com/lx04/mic/CuePlayer.java`、`MicCue.java` | 本地 SoundPool 提示音、播放条件、开关去重与 PCM WAV 生成 |
| `src/com/lx04/mic/BroadcastControl.java` | UDP 认证请求/ACK、nonce 缓存与 HMAC 校验 |
| `src/com/lx04/mic/MicStatusProvider.java` | 对外提供 `content://com.lx04.mic.status/held` 占用状态 |
| `src/com/lx04/mic/VoiceOrb.java`、`OrbBounds.java`、`Overlay.java` | 灵动球窗口、动画、拖动边界与悬浮窗权限 |
| `src/com/lx04/mic/Dsp.java`、`Echo.java`、`Adpcm.java`、`Net.java` | 音频处理、回声消除、IMA ADPCM 编解码与网络传输 |
| `res/` | 由 Material Icons 转换的矢量图标与界面资源 |
| `test/com/lx04/mic/SelfTest.java` | JDK 可运行的纯逻辑自检 |
| `build.ps1`、`AndroidBuild.ps1` | 离线编译、测试、签名、验签与产物复制 |

## 构建与测试

需要 JDK 17、Android SDK 36 与 Build Tools 36.x；可通过 `-JavaHome`、`-SdkRoot`、`-BuildTools`、`-AndroidJar` 指向本机路径，或用 `JAVA_HOME` / `ANDROID_HOME` 环境变量。

```powershell
# 纯 Java 自检（无需设备）
.\build.ps1 -TestOnly

# 未签名编译检查
.\build.ps1 -Unsigned

# 正式签名构建：密钥库请放在仓库外，口令通过环境变量提供
.\build.ps1 -JavaHome <JDK17> -SdkRoot <AndroidSdk> -KeyStore <keystore>
```

`-TestOnly` 检查 `CuePlayer.java` 创建了 `SoundPool`，禁止使用音频焦点 API、`AudioTrack` 和 `MediaPlayer`。桌面自检覆盖协议、状态机、提示音策略、WAV 格式、窗口边界和广播 HMAC。它不会在 Android 上播放声音或验证蓝牙路由。未签名构建需要本机 Android SDK 的 `aapt2`、`d8`、`zipalign` 和 `apksigner`。

签名参数可通过 `LX04_MIC_STORE_PASSWORD`、`LX04_MIC_KEY_PASSWORD` 设置；脚本核对证书 SHA-256 与包元数据后，将 `lx04-mic-v1.0.0.apk` 复制到 `artifacts/`。仓库不附带签名密钥。

## 安装与运行

```powershell
adb -s <device-ip>:5555 install -r .\artifacts\lx04-mic-v1.0.0.apk
adb -s <device-ip>:5555 shell appops set com.lx04.mic SYSTEM_ALERT_WINDOW allow
adb -s <device-ip>:5555 shell am start-foreground-service -n com.lx04.mic/.MicService
```

- 服务通过本机 `127.0.0.1:5555` root adbd 调用 `tinycap`、`mivpm`、`iptables` 等系统工具，不替换原厂桌面。
- 首次启动若电脑已连接 ADB，会学习电脑 IPv4 并尝试把 5555 来源限制为回环与已学习地址；规则不完整时在主界面提示。
- 灵动球显示准备、等待蓝牙和使用中状态，并随音量变化；提示音遵循系统媒体音量、静音与勿扰。
- 提示音由 `SoundPool` 本地播放，不申请或释放音频焦点，不切换 SCO、电话模式或系统音量。
- 悬浮球采用约 `420x112` 的玻璃胶囊设计，在 `800x480` 面板上默认顶部居中。锁屏时使用紧凑尺寸停靠右侧，并保留拖拽、非焦点和无障碍描述。
- LX04 主界面可见时使用内嵌灵动球并隐藏悬浮窗，离开主界面后恢复悬浮球。设置页、系统界面、通知栏等焦点变化不会让提醒消失，屏幕熄灭时才隐藏，系统 Keyguard 和 Micolauncher 自定义锁屏使用右侧紧凑布局。
- 电脑语音采集会在确认 `mivpm` 停止后启动 `tinycap`，只丢弃约 500 ms 的启动噪声，以缩短从 `MIC_ON` 到首帧有效音频的延迟。
- 占用状态通过 `content://com.lx04.mic.status/held` 暴露给同设备上的语音应用（如支持协作判定的客户端）。
- 默认 UDP 端口 `38888`；应用不保存电脑或账号密码，设备序列号通过 adb 或本机配置指定。

## 音频路由验证

在已测 LX04 的 Android 8.1 上，`AudioTrack` 即使不申请音频焦点，使用 `USAGE_MEDIA` 或 `USAGE_ASSISTANCE_SONIFICATION` 仍会触发 `MediaRouterService` 的播放活动回调。随后可能出现 `restoreBluetoothA2dp(false)`、`setBluetoothA2dpOn(false)` 和 `FORCE_NO_BT_A2DP`，打断电脑的 A2DP 通话音频。该版本的 `AudioPlaybackMonitor` 跳过 `PLAYER_TYPE_JAM_SOUNDPOOL`。换用 `SoundPool` 后，现场在开关提示音时刻未观察到对应的路由恢复记录。其他固件仍需复测。

服务在后台生成两段临时 WAV 并异步预加载。确认 `mivpm` 停止后才触发开麦提示，关麦请求触发对应的结束提示。重复请求不重播，新状态会取代旧的待播提示。到播放时刻仍未加载完成时最多再等 240 ms。写入或加载失败时跳过缺失的声音，之后可重试。仅在音频模式和铃声模式正常、通话快照为空闲、勿扰允许全部打扰、媒体音量非零且未静音时播放，并在系统支持时检查主静音。

真机复测时让电脑持续通过 A2DP 播放通话音频，先确认声音连续，再分别开麦和关麦。仅在本机按时间对照 `logcat`，确认两次都有 `cue played edge=on` 或 `cue played edge=off` 对应标记，再检查同一时段是否有上述路由恢复动作，并实际听辨电脑音频有无中断。跳过提示或播放失败的样本不能证明路由正常。另在静音、勿扰和设备本地通话时确认提示被抑制。无需导出原始日志。

## 安全与许可

- UDP 共享密钥认证不是强身份认证，只在可信局域网使用；请勿在不可信网络开放 adbd 5555，也不要把个人设备地址、账号或密钥写入仓库。
- 本应用派生自 [peachis/lx04-bt-mic](https://github.com/peachis/lx04-bt-mic)，采用 [MIT 许可](LICENSE)。图标与抓音参考见 [NOTICE](NOTICE)，第三方许可证原文见 [LICENSES](LICENSES/)。
- 本项目为个人项目，与小米公司无关联；相关商标归各自权利人所有。
