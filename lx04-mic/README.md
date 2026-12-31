# lx04-mic

小爱触屏音箱 LX04（Android 8.1，已 root）的按需蓝牙麦克风应用（`com.lx04.mic`）：电脑占用默认麦克风时通过 UDP 认证请求接管，采集并处理音频后经蓝牙 RFCOMM 回传电脑。

## 目录结构

| 路径 | 职责 |
| --- | --- |
| `AndroidManifest.xml` | 包名、版本 `1.0.0`（`versionCode=10000`）、组件与权限声明 |
| `src/com/lx04/mic/MicService.java` | 前台服务、采集生命周期、`tinycap`/`mivpm`/防火墙协作、提示音与灵动球调度 |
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
- 占用状态通过 `content://com.lx04.mic.status/held` 暴露给同设备上的语音应用（如支持协作判定的客户端）。
- 默认 UDP 端口 `38888`；应用不保存电脑或账号密码，设备序列号通过 adb 或本机配置指定。

## 安全与许可

- UDP 共享密钥认证不是强身份认证，只在可信局域网使用；请勿在不可信网络开放 adbd 5555，也不要把个人设备地址、账号或密钥写入仓库。
- 本应用派生自 [peachis/lx04-bt-mic](https://github.com/peachis/lx04-bt-mic)，采用 [MIT 许可](LICENSE)。图标与抓音参考见 [NOTICE](NOTICE)，第三方许可证原文见 [LICENSES](LICENSES/)。
- 本项目为个人项目，与小米公司无关联；相关商标归各自权利人所有。
