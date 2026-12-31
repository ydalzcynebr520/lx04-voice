# mic-bridge

Windows 按需麦克风桥接触发器与 C++20 源码，包含 UDP 控制、Core Audio 监控、蓝牙 RFCOMM 音频与 WASAPI 输出。

## 目录内容

- `main.cpp`、`base.cpp`、`bridge.hpp`：进程入口、所有权互斥、协作停止与状态输出。
- `control.cpp`：UDP 发现与 HMAC-SHA256 认证控制。
- `monitor.cpp`：Core Audio `CABLE Output` 录音端点监控与防抖判定。
- `audio.cpp`：RFCOMM 连接、IMA ADPCM 解码与 WASAPI 输出。
- `lx04_bt.py`：保留的 Python 调试/兼容实现，不参与原生发布运行。
- `build.ps1`、`test_*.cpp`、`test_*.py`、`test_install.ps1`：离线构建与测试。
- `artifacts/`：`lx04-mic.exe` 发布文件、`SHA256SUMS.txt`、`install.ps1`、`install.bat`、`LICENSE`。
- 根目录 `install.ps1`、`install.bat` 为源码目录入口，转调 `artifacts/` 中的发布安装脚本。

## 何时开麦和释放

自动模式枚举全部活动录音端点，按 `FriendlyName` / `DeviceDesc` 匹配 VB-CABLE 的 `CABLE Output`（不区分大小写，允许 `CABLE Output (VB-Audio Virtual Cable)` 等后缀，不匹配默认录音设备或其他端点）。每个匹配端点独立读取音频会话并排除系统声音、零进程号和桥接自身，任一匹配端点确认有活动采集会话即视为占用。会话和设备通知触发复查，另有定时扫描兜底。默认 `--poll 2`，事件订阅不完整时扫描间隔最多 500 ms。只有成功取得占用或空闲快照后才发布监听就绪标记。

选择目标端点而不是系统默认录音，是因为微信等应用可能先短暂打开默认输入再切换到自选的 `CABLE Output`；监听默认输入会在默认输入空闲后误判释放，导致通话中突然掉线。请在微信、会议软件或 Windows 声音设置中把麦克风设为 `CABLE Output`。未安装或未找到 `CABLE Output` 时桥接会报告监听错误，不会误用其他麦克风。

- `--debounce` 默认 1.2 秒，开关两侧均使用。发现设备后会在发送 ON 前复查占用，避免短录音结束后才开麦。
- `--linger` 默认 0，范围为 0 到 5 秒（含两端），可用小数，向上取整到毫秒。自动模式和模拟占用的正常空闲等待为 `debounce + linger`。例如 `--debounce 1.2 --linger .8` 要求连续空闲 2 秒。期间恢复占用会取消释放。它不延长开麦等待，也不延长断链、停止等异常清理。

| 源码中的释放原因 | 日志中的原因 | 触发条件 |
| --- | --- | --- |
| `idle` | `idle` | 持续空闲达到上述等待时间 |
| `unknownGrace` | `unknown_grace` | 占用期间监控失去可信快照，首次不确定起最多宽限 5 秒。短暂空闲与查询失败交替不会延长上限，确认重新占用会清除上限 |
| `link` | `link` | 音频线程退出，包括 RFCOMM 断开、5 秒无完整包或渲染启动后 3 秒无成功写入 |
| `reset` | `reset` | 收到睡眠或恢复事件，或自动模式主循环检测到超过 12 秒的异常间隔并重置监听 |
| `stop` | `stop` | 协作停止、退出，或完整自检正常收尾 |
| `startup` | `startup` | 激活失败，包括 ON 可能已送达但未确认、已确认后无法启动音频任务 |

一旦 ON 可能已送达，即使取消或丢失应答也要补发 OFF。释放时先通知音频线程取消，再发 OFF，等待线程退出后才释放所有权。UDP 清理固定在原目标，未确认期间暂停新的激活。自动模式下从首次释放失败起约 25 秒后停止向旧地址重试，后续占用重新发现。ADB 不使用这个 UDP 截止时间。

## 如何判断耗时

桥接程序目录下的 `lx04-mic.log` 记录分阶段耗时。`stage=detect` 表示已通过开麦防抖，`stage=control_ack` 表示控制已确认。启用音频后，还可见 `stage=rfcomm`（连接并发送时间）、`stage=first_packet`（首个完整包）和 `stage=render`（输出启动）。首包可能仍是保活静音。自动或模拟模式的 `elapsed_ms` 均相对于本次连续占用的首次检测，包含防抖时间。比较阶段耗时要取差值。

需要发送 OFF 时，`stage=release` 记录本次释放尝试结束的时间，包含占用时长。只凭这个值无法判断关麦延迟。`off_ack=true` 表示控制发送获得确认，设备端停采与恢复唤醒仍需单独核实。`off_ack=false` 表示待确认。没有送出 ON 的路径可能没有释放记录。

## 构建与测试

需要 Visual Studio C++ x64 生成工具（`vcvars64.bat` 自动通过 `vswhere` 定位，也可用 `-VcVars` 指定）；可选 Python 用于兼容与 CLI 测试。

```powershell
# 仅构建并运行测试，不复制产物到 artifacts
.\build.ps1 -TestOnly
# 指定解释器以确保同时运行两套 Python 测试
.\build.ps1 -TestOnly -Python '<python.exe>'
# 使用上一步生成的隔离 CLI 单独复测生命周期
.\test_lifecycle.ps1

# 构建、测试并输出 artifacts\lx04-mic.exe
.\build.ps1
```

- `-TestOnly` 生成隔离的测试程序，不更新发布目录。原生测试读取 `tests/adpcm_ref.txt`，覆盖协议、参数边界、防抖、回退、互斥、ADB 子进程取消、回环分包、启动失败与收包和输出看门狗。`test_sessions.cpp` 用内存 COM 替身验证 CABLE Output 名称识别、多端点去重、先通知后枚举、会话替换、过期、订阅失败与注销。
- `test_install.ps1` 使用测试安装目录和测试 CLI。`-TestOnly` 还自动调用 `test_lifecycle.ps1`，用回环 UDP 和模拟监视器检查短暂空闲、监视器恢复及宽限、断链、启动失败、ON 期间停止、丢 ACK 后补偿和发现期间占用消失。它检查阶段字段，不连接音箱。
- 有 Python 时运行 `test_switcher.py` 与 `test_cli.py`。`tests/offline_reference.py` 为兼容模块替换测试用协议常量。离线测试不覆盖真实蓝牙、声卡驱动、电源切换或音箱端操作。
- 安装脚本按现有发布布局校验 `SHA256SUMS.txt` 与 PE 头；重新构建发布文件后请同步更新 `artifacts/SHA256SUMS.txt`。

## 发布版检查与安装

```powershell
.\artifacts\lx04-mic.exe --status
.\artifacts\lx04-mic.exe --check-local
.\artifacts\install.bat -NoOpenSettings
.\artifacts\install.ps1 -Status
```

默认 ADB 序列号占位为 `192.0.2.10:5555`，请通过命令行参数或 `LX04_SERIAL` 环境变量改为你的设备地址。安装前需自备 VB-CABLE（<https://vb-audio.com/Cable/>），脚本会检测 `CABLE Output` 录音端点。

## 许可证与声明

MIT，见 [LICENSE](LICENSE)；第三方组件与不随仓库分发的内容见 [NOTICE](NOTICE)。
