using System;
using System.IO;
using System.Reflection;
using System.Text;
using System.Windows;
using Scroff.Services;
using Scroff.Updating;
using Scroff.ViewModels;
using Scroff.Views;
using SDIcon = System.Drawing.Icon;
using ToolTipIcon = System.Windows.Forms.ToolTipIcon;

// 同时引入 WinForms（托盘）与 WPF 时消除 Application/MessageBox 歧义
using Application = System.Windows.Application;
using MessageBox = System.Windows.MessageBox;

namespace Scroff;

/// <summary>
/// 应用启动引导：两个瘦壳（net8 / net48）共用同一份启动装配逻辑——
/// 主窗口、系统托盘、网络监控、全局异常处理与退出清理。
/// 壳的 App.xaml.cs 只需在 OnStartup 调用 <see cref="Start"/>、OnExit 调用 Dispose。
/// </summary>
public sealed class AppBootstrapper : IDisposable
{
    private static readonly string CrashLogFile = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
        "Scroff", "scroff-crash.log");

    private readonly Application _app;
    private TrayService? _tray;
    private MainWindow? _mainWindow;
    private NetworkMonitorService? _networkMonitor;
    private UpdateService? _updater;
    private UpdateWindow? _updateWindow;
    private bool _disposed;

    public AppBootstrapper(Application app)
    {
        _app = app ?? throw new ArgumentNullException(nameof(app));

        // 在 XAML 解析前就兜住 AppDomain 级未处理异常，避免启动期崩溃无记录
        AppDomain.CurrentDomain.UnhandledException += (s, args) =>
            LogCrash("AppDomain.UnhandledException", args.ExceptionObject as Exception);
    }

    public void Start()
    {
        _app.DispatcherUnhandledException += OnDispatcherUnhandled;

        // 创建主窗（手动 new 以便把引用交给托盘）
        _mainWindow = new MainWindow();
        _mainWindow.Show();

        // 初始化系统托盘
        _tray = new TrayService("Scroff · 屏幕定时开关", LoadAppIcon());
        _tray.ShowWindowRequested += OnTrayShowWindow;
        _tray.TurnOffRequested += () => RunMainCommand("TurnOffNow");
        _tray.TurnOnRequested += () => RunMainCommand("TurnOnNow");
        _tray.UpdateCheckRequested += OnTrayCheckUpdate;
        _tray.ExitRequested += OnTrayExit;

        StartNetworkMonitor();
        StartUpdater();
    }

    private void OnDispatcherUnhandled(object sender, System.Windows.Threading.DispatcherUnhandledExceptionEventArgs args)
    {
        LogCrash("DispatcherUnhandledException", args.Exception);
        MessageBox.Show(
            "发生未处理的异常：" + args.Exception.Message + "\n\n详情已写入: " + CrashLogFile,
            "错误", MessageBoxButton.OK, MessageBoxImage.Error);
        args.Handled = true;
    }

    /// <summary>启动网络监控：把后台线程事件桥接到 UI 线程的 MainViewModel。</summary>
    private void StartNetworkMonitor()
    {
        try
        {
            if (_mainWindow?.DataContext is not MainViewModel vm) return;
            var settings = vm.Storage.LoadSettings();
            _networkMonitor = new NetworkMonitorService(vm.Storage, settings);
            _networkMonitor.NetworkEvent += (action, message) =>
                _app.Dispatcher.Invoke(() => vm.OnNetworkEvent(action, message));
            _networkMonitor.Start();
        }
        catch (Exception ex)
        {
            LogCrash("StartNetworkMonitor", ex);
            MessageBox.Show("网络监控启动失败：" + ex.Message, "提示",
                MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private void OnTrayShowWindow()
    {
        if (_mainWindow == null) return;
        if (!_mainWindow.IsVisible) _mainWindow.Show();
        if (_mainWindow.WindowState == WindowState.Minimized)
            _mainWindow.WindowState = WindowState.Normal;
        _mainWindow.Activate();
        _mainWindow.Topmost = true;
        _mainWindow.Topmost = false; // 闪烁抢焦点
        _mainWindow.Focus();
    }

    private void OnTrayExit()
    {
        if (_mainWindow != null) _mainWindow.AllowClose = true;
        _app.Shutdown();
    }

    #region 自动更新

    /// <summary>启动自动更新模块（定时 12:30 检查 + 补检 + 启动期残留清理）。失败不影响主流程。</summary>
    private void StartUpdater()
    {
        try
        {
            _updater = new UpdateService(_app.Dispatcher);
            _updater.StartupWarning += message => _app.Dispatcher.BeginInvoke(new Action(() =>
                _tray?.ShowBalloon("Scroff 更新", message, ToolTipIcon.Warning)));
            _updater.CheckCompleted += OnUpdateCheckCompleted;
            _updater.Initialize();
        }
        catch (Exception ex)
        {
            LogCrash("StartUpdater", ex);
        }
    }

    private void OnTrayCheckUpdate() => _updater?.CheckNow();

    /// <summary>
    /// 版本检查结果分流：最新/失败 → 托盘气泡（仅手动检查提示）；
    /// 可选/强制更新 → 弹窗。同一时刻只保留一个更新弹窗。
    /// </summary>
    private void OnUpdateCheckCompleted(UpdateCheckResult result)
    {
        switch (result.Kind)
        {
            case UpdateKind.UpToDate:
                if (result.IsManual)
                    _tray?.ShowBalloon("Scroff 更新", $"当前已是最新版本 {result.LocalVersionText}");
                return;
            case UpdateKind.CheckFailed:
                _tray?.ShowBalloon("Scroff 更新", result.ErrorMessage ?? "检查更新失败", ToolTipIcon.Warning);
                return;
        }

        if (_updateWindow != null) return;
        if (_updater == null || result.Manifest == null) return;

        var win = new UpdateWindow(_updater, result);
        _updateWindow = win;
        win.Closed += (s, e) =>
        {
            if (ReferenceEquals(_updateWindow, win)) _updateWindow = null;
        };
        if (_mainWindow != null && _mainWindow.IsVisible) win.Owner = _mainWindow;
        win.ShowDialog();

        // 强制/自动更新流程：安装脚本已在等待本进程退出，这里退出应用交给脚本替换重启
        if (win.InstallRequested)
        {
            if (_mainWindow != null) _mainWindow.AllowClose = true;
            _app.Shutdown();
        }
    }

    #endregion

    /// <summary>把托盘点击转给 MainViewModel 的命令（命令名 + "Command"）。</summary>
    private void RunMainCommand(string commandName)
    {
        if (_mainWindow?.DataContext is MainViewModel vm)
        {
            typeof(MainViewModel).GetProperty(commandName + "Command")?.GetValue(vm);
        }
    }

    /// <summary>从入口 exe 提取图标作为托盘图标，失败退回系统默认图标。</summary>
    private static SDIcon LoadAppIcon()
    {
        try
        {
            var exePath = Assembly.GetEntryAssembly()?.Location;
            if (!string.IsNullOrEmpty(exePath) && File.Exists(exePath))
            {
                using var icon = SDIcon.ExtractAssociatedIcon(exePath);
                if (icon != null) return (SDIcon)icon.Clone();
            }
        }
        catch { /* 退回默认图标 */ }
        return System.Drawing.SystemIcons.Application;
    }

    /// <summary>记录崩溃日志，遍历整条 InnerException 链。</summary>
    private static void LogCrash(string source, Exception? ex)
    {
        try
        {
            var dir = Path.GetDirectoryName(CrashLogFile);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);

            var sb = new StringBuilder();
            sb.AppendLine($"[{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff}] {source}");
            int depth = 0;
            var current = ex;
            while (current != null)
            {
                var prefix = depth == 0 ? "" : $"  Inner[{depth}]: ";
                sb.AppendLine(prefix + "Type: " + current.GetType().FullName);
                sb.AppendLine(prefix + "Message: " + current.Message);
                if (!string.IsNullOrEmpty(current.StackTrace))
                    sb.AppendLine(prefix + "Stack: " + current.StackTrace);
                current = current.InnerException;
                depth++;
            }
            sb.AppendLine(new string('-', 60));
            File.AppendAllText(CrashLogFile, sb.ToString(), new UTF8Encoding(false));
        }
        catch { /* 日志失败不影响主流程 */ }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _tray?.Dispose();
        _networkMonitor?.Dispose();
        _updater?.Dispose();
    }
}
