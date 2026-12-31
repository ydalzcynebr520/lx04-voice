# mic-bridge

Windows 按需麦克风桥接触发器与 C++20 源码，包含 UDP 控制、Core Audio 监控、蓝牙 RFCOMM 音频与 WASAPI 输出。

## 目录内容

- `main.cpp`、`base.cpp`、`bridge.hpp`：进程入口、所有权互斥、协作停止与状态输出。
- `control.cpp`：UDP 发现与 HMAC-SHA256 认证控制。
- `monitor.cpp`：Core Audio 默认录音端点监控与防抖判定。
- `audio.cpp`：RFCOMM 连接、IMA ADPCM 解码与 WASAPI 输出。
- `lx04_bt.py`：保留的 Python 调试/兼容实现，不参与原生发布运行。
- `build.ps1`、`test_*.cpp`、`test_*.py`、`test_install.ps1`：离线构建与测试。
- `artifacts/`：`lx04-mic.exe` 发布文件、`SHA256SUMS.txt`、`install.ps1`、`install.bat`、`LICENSE`。
- 根目录 `install.ps1`、`install.bat` 为源码目录入口，转调 `artifacts/` 中的发布安装脚本。

## 构建与测试

需要 Visual Studio C++ x64 生成工具（`vcvars64.bat` 自动通过 `vswhere` 定位，也可用 `-VcVars` 指定）；可选 Python 用于兼容与 CLI 测试。

```powershell
# 仅构建并运行测试，不复制产物到 artifacts
.\build.ps1 -TestOnly

# 构建、测试并输出 artifacts\lx04-mic.exe
.\build.ps1
```

- 原生测试读取 `tests/adpcm_ref.txt` 音频回归向量，不依赖其他源码目录。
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
