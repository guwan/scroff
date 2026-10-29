using System.Windows;

// 同时引入 WinForms 与 WPF 时消除 Application 歧义
using Application = System.Windows.Application;

namespace Scroff;

/// <summary>
/// Win7 兼容（net48, x86）瘦壳入口。所有启动装配（主窗/托盘/网络监控/异常/退出清理）
/// 统一在共享内核的 <see cref="AppBootstrapper"/> 中实现。
/// </summary>
public partial class App : Application
{
    private AppBootstrapper? _bootstrapper;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        _bootstrapper = new AppBootstrapper(this);
        _bootstrapper.Start();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _bootstrapper?.Dispose();
        base.OnExit(e);
    }
}
