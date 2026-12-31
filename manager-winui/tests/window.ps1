# Windows PowerShell, interactive Explorer session. Offline startup suppresses polling and writes.
$ErrorActionPreference = 'Stop'
$work = [IO.Path]::GetFullPath("$PSScriptRoot\..\build\test")
$exe = Join-Path $work 'pc\artifacts\LX04Manager\LX04Manager.exe'
if (!(Test-Path -LiteralPath $exe -PathType Leaf)) { throw 'Run build.ps1 -Test first' }
$env:TMP = $env:TEMP = $work
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class ManagerWindowTest {
    [StructLayout(LayoutKind.Sequential)]
    struct Icon { public int size; public IntPtr window; public uint id; public Guid guid; }
    [StructLayout(LayoutKind.Sequential)]
    struct Rect { public int left, top, right, bottom; }
    [DllImport("shell32.dll")] static extern int Shell_NotifyIconGetRect(ref Icon icon, out Rect rect);
    [DllImport("user32.dll",CharSet=CharSet.Unicode)] static extern IntPtr FindWindow(string cls, string title);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
    [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
    [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr h);
    [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr h, uint msg, IntPtr w, IntPtr l);
    [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr w, IntPtr after, int x, int y, int width, int height, uint flags);
    [DllImport("user32.dll")] static extern uint GetDpiForWindow(IntPtr w);
    public static bool Resize(IntPtr w, int width, int height) {
        int dpi=(int)GetDpiForWindow(w);
        return SetWindowPos(w,IntPtr.Zero,0,0,width*dpi/96,height*dpi/96,0x16);
    }
    public static IntPtr Owned(int pid) {
        IntPtr h=FindWindow(null,"LX04 \u7ba1\u7406\u4e2d\u5fc3 (offline)");
        uint owner;
        GetWindowThreadProcessId(h,out owner);
        return owner==pid?h:IntPtr.Zero;
    }
    public static bool Tray(IntPtr h) {
        Icon icon=new Icon { size=Marshal.SizeOf(typeof(Icon)),window=h,id=1 };
        Rect rect;
        return Shell_NotifyIconGetRect(ref icon,out rect)>=0;
    }
}
'@
function Wait-ManagerState([scriptblock] $Check, [string] $Label) {
    $until = [DateTime]::UtcNow.AddSeconds(10)
    do {
        if (& $Check) { return }
        Start-Sleep -Milliseconds 100
    } while ([DateTime]::UtcNow -lt $until)
    throw "Timed out waiting for $Label, exited=$($primary.HasExited) visible=$([ManagerWindowTest]::IsWindowVisible($window)) iconic=$([ManagerWindowTest]::IsIconic($window)) tray=$([ManagerWindowTest]::Tray($window))"
}
function Get-ManagerElement([string] $Name) {
    $root = [Windows.Automation.AutomationElement]::FromHandle($window)
    $condition = [Windows.Automation.PropertyCondition]::new([Windows.Automation.AutomationElement]::NameProperty,$Name)
    $root.FindFirst([Windows.Automation.TreeScope]::Descendants,$condition)
}
function Invoke-ManagerButton([string] $Name) {
    $item = Get-ManagerElement $Name
    if (!$item) { throw "Button missing $Name" }
    $item.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
}
function Test-ManagerPages([int] $Width,[int] $Height) {
    if (![ManagerWindowTest]::Resize($window,$Width,$Height)) { throw 'Window resize failed' }
    $pages = [ordered]@{
        '总览' = '管理麦克风','管理设备','管理大爱AI'
        '麦克风与服务' = '检查服务','启动服务','停止服务','重启服务','更新部署','查看日志','最近错误','打开日志目录','复制脱敏诊断','完整自检'
        '设备与权限' = '授权悬浮窗','安装 / 更新 APK','检查 5555 防火墙','截取屏幕'
        '大爱AI' = '读取配置','发送模拟语音','原厂 TTS 播报','停止播报','清空记忆','安装 / 更新核心','安装 / 更新设置页'
        '设置' = '打开数据目录','关闭时收至托盘','桥接服务登录自启动','管理中心登录自启动','项目目录','APK 目录','使用说明','退出管理中心'
    }
    foreach ($name in $pages.Keys) {
        Invoke-ManagerButton $name
        Wait-ManagerState { Get-ManagerElement $pages[$name][0] } "page $name"
        $bounds = [Windows.Automation.AutomationElement]::FromHandle($window).Current.BoundingRectangle
        foreach ($label in $pages[$name]) {
            $control = Get-ManagerElement $label
            if (!$control) { throw "Missing $name control $label" }
            if ($label -in '启动服务','停止服务','重启服务','复制脱敏诊断' -and $control.Current.IsEnabled) {
                throw "Offline action enabled: $label"
            }
            $rect = $control.Current.BoundingRectangle
            if (!$rect.IsEmpty -and ($rect.Left -lt $bounds.Left -or $rect.Right -gt $bounds.Right)) {
                throw "Horizontal overflow $name $label at $Width"
            }
            if ($label -eq '打开数据目录') {
                $path = Get-ManagerElement (Join-Path (Split-Path $exe) 'data')
                if (!$path -or $path.Current.IsOffscreen -or $path.Current.BoundingRectangle.Right -gt $rect.Left -or
                    $rect.IsEmpty -or $control.Current.IsOffscreen -or !$control.Current.IsEnabled -or
                    !$control.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern)) {
                    throw "Data path or button inaccessible at $Width"
                }
            }
        }
        if ((Get-ManagerElement '日志') -or (Get-ManagerElement '资源与产物')) { throw 'Removed navigation is still exposed' }
    }
    Write-Output "All five pages and key controls verified at ${Width}x${Height}"
}
function Test-ManagerRestored([string] $Arguments) {
    $second = Start-Process -FilePath $exe -ArgumentList $Arguments -PassThru -WindowStyle Hidden
    if (!$second.WaitForExit(10000) -or $second.ExitCode -ne 0) { throw "Second launch failed ($($second.ExitCode))" }
    Wait-ManagerState { [ManagerWindowTest]::IsWindowVisible($window) -and ![ManagerWindowTest]::IsIconic($window) } 'window restored'
    if ($primary.HasExited -or [ManagerWindowTest]::Owned($primary.Id) -ne $window) { throw 'Original instance lost' }
    Write-Output "Second PID $($second.Id) $Arguments exited 0, restored original HWND $window"
}
# Ordinary desktop and smoke instances have separate mutexes. Never target their windows.
$offline = $null
if ([Threading.Mutex]::TryOpenExisting('Local\LX04ManagerOffline',[ref]$offline)) {
    $offline.Dispose()
    throw 'Close the offline preview before testing'
}
$env:LOCALAPPDATA = $work
$primary = Start-Process -FilePath $exe -ArgumentList '--offline --login --minimized' -PassThru -WindowStyle Hidden
try {
    Wait-ManagerState { [ManagerWindowTest]::Owned($primary.Id) -ne [IntPtr]::Zero } 'first HWND'
    $window = [ManagerWindowTest]::Owned($primary.Id)
    Wait-ManagerState { [ManagerWindowTest]::Tray($window) } 'tray icon'
    if ([ManagerWindowTest]::IsWindowVisible($window)) { throw 'Minimized startup was visible' }
    Write-Output "Primary PID $($primary.Id) HWND $window started hidden with registered tray icon"
    Test-ManagerRestored '--offline'
    $primary.Refresh()
    $runtime = @($primary.Modules | Where-Object ModuleName -In 'Microsoft.WindowsAppRuntime.dll','Microsoft.ui.xaml.dll','Microsoft.UI.Xaml.Controls.dll','DWriteCore.dll')
    if ($runtime.Count -lt 3) { throw 'Expected WinUI modules were not loaded' }
    foreach ($module in $runtime) {
        if ([IO.Path]::GetDirectoryName($module.FileName) -ne [IO.Path]::GetDirectoryName($exe)) { throw "Non-local runtime $($module.FileName)" }
    }
    Write-Output "Local modules $($runtime.ModuleName -join ', ')"
    [void][ManagerWindowTest]::PostMessage($window,0x112,[IntPtr]0xF020,[IntPtr]::Zero)
    Wait-ManagerState { ![ManagerWindowTest]::IsWindowVisible($window) -and [ManagerWindowTest]::Tray($window) } 'minimize to tray'
    foreach ($arg in '--offline --minimized','--offline --login') {
        $login = Start-Process -FilePath $exe -ArgumentList $arg -PassThru -WindowStyle Hidden
        if (!$login.WaitForExit(10000) -or $login.ExitCode -ne 0) { throw 'Delayed login failed' }
        Start-Sleep -Milliseconds 400
        if ([ManagerWindowTest]::IsWindowVisible($window) -or ![ManagerWindowTest]::Tray($window)) { throw 'Delayed login stole focus' }
        Write-Output "Delayed launch $arg exited 0, primary stayed in tray"
    }
    Test-ManagerRestored '--offline'
    if (![ManagerWindowTest]::PostMessage($window,0x10,[IntPtr]::Zero,[IntPtr]::Zero)) { throw 'WM_CLOSE was not posted' }
    Wait-ManagerState { ![ManagerWindowTest]::IsWindowVisible($window) -and [ManagerWindowTest]::Tray($window) } 'close to tray'
    [void][ManagerWindowTest]::PostMessage($window,0x8029,[IntPtr]::Zero,[IntPtr]0x10400)
    Wait-ManagerState { [ManagerWindowTest]::IsWindowVisible($window) } 'tray callback'
    Write-Output 'Minimize, close to tray, and simulated NIN_SELECT callback passed'
    Test-ManagerPages 860 640
    Test-ManagerPages 1174 827
    Test-ManagerPages 1190 866
    Invoke-ManagerButton '退出管理中心'
    if (!$primary.WaitForExit(10000) -or $primary.ExitCode -ne 0) { throw 'Exit via Settings failed' }
    if ([ManagerWindowTest]::Tray($window)) { throw 'Tray icon still registered' }
    Write-Output 'Settings exit 0, tray icon removed'
} finally {
    if (!$primary.HasExited) { $primary.Kill(); $primary.WaitForExit() }
}
