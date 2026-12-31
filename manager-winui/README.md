# manager-winui

LX04 管理中心的 WinUI 3 桌面程序源码，包含五页界面、便携数据目录、构建测试与发布目录。

## 目录布局

- 根目录 `*.cpp`、`*.h`、`*.inl`：窗口、五页界面、导航、动画、轮询调度、配置存储、进程控制、桥接管理、ADB 设备操作与协议/音频辅助。
- `build.ps1`：离线构建、运行库复制、清单生成与 `-Test` 离线/安装器/冒烟测试。
- `tests/`：`offline.cpp` 离线逻辑测试、`install.ps1` 安装替身测试、`release.ps1` 清单白名单测试、`window.ps1`/`capture.ps1` 窗口与冒烟测试。
- `tools/Release-Files.ps1`：发布清单与哈希校验；`tools/lx04_bt.py`：协议常量参考，用于构建时生成 `protocol.h`。
- `pc/artifacts/`：发布目录，主程序位于 `pc/artifacts/LX04Manager/`，包含 WinUI 运行库、`lx04-mic.exe` 与安装脚本。
- `android/artifacts/`：离线布局测试用的占位 APK 文件名，不是可安装的真实安装包；请从对应源码自行编译签名。
- `pc/artifacts/LX04Manager/data/`：便携运行数据目录，已在 `.gitignore` 中排除，不随仓库提交。

## 构建环境

需要 Visual Studio 2022/2026 C++ x64 生成工具、Windows SDK `10.0.26100.0`、NuGet 缓存中的 Windows App SDK 1.8 与 WebView2 Core 包；默认通过 `vswhere` 定位 Visual Studio，也可用 `-VS` 指定安装目录。

```powershell
# 构建并运行完整测试
.\build.ps1 -Test

# 重新生成投影并完整构建
.\build.ps1 -Rebuild -Test

# 仅构建
.\build.ps1
```

构建产物输出到 `pc\artifacts\LX04Manager\LX04Manager.exe`，命令行编译使用 `/d1trimfile` 避免把本机源码路径写入可执行文件。

## 运行与测试

```powershell
.\pc\artifacts\LX04Manager\LX04Manager.exe --offline
.\pc\artifacts\LX04Manager\LX04Manager.exe --smoke-test --capture
.\tests\window.ps1
.\tests\capture.ps1
```

默认设备序列号为占位值 `192.0.2.10:5555`，可在设置页或 `--serial` 参数中改为自己的设备地址。便携数据默认位于程序目录上级计算出的项目根目录下的数据目录；可通过 `suite_root` 设置覆盖。

详细页面、线程、便携存储与限制：
- 管理中心使用 WinUI 3 无浏览器宿主，直接通过 ADB 与本地桥接进程工作。
- 配置、桥接安装、设备操作均在独立测试替身中验证；真实设备操作前请确认目标序列号和网络环境。
- 安装脚本会检测 `CABLE Output` 端点；未安装 VB-CABLE 时请在 <https://vb-audio.com/Cable/> 获取（不随仓库分发）。

## 许可证

MIT，见 [LICENSE](LICENSE)；第三方与不随仓库分发的内容见 [NOTICE](NOTICE)。
