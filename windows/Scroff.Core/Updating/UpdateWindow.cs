using System;
using System.Threading;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using Scroff.Services;

// UseWindowsForms 使 WinForms 同名控件类型产生歧义，统一指向 WPF（与 MainWindow.xaml.cs 同一套做法）
using Button = System.Windows.Controls.Button;
using Color = System.Windows.Media.Color;
using HorizontalAlignment = System.Windows.HorizontalAlignment;
using Orientation = System.Windows.Controls.Orientation;
using ProgressBar = System.Windows.Controls.ProgressBar;
using TextBox = System.Windows.Controls.TextBox;
using Timer = System.Threading.Timer;

namespace Scroff.Updating;

/// <summary>
/// 更新提示弹窗（纯代码构建，无 XAML，net8 / net48 共用）。
/// 可选更新：前往下载页面 / 自动更新 / 跳过该版本 / 取消；
/// 强制更新：仅"立即更新"，禁用关闭与取消。
/// 下载在后台进行，进度条 + 百分比展示；失败降级为错误提示 + 重试。
/// </summary>
public sealed class UpdateWindow : Window
{
    private static readonly Color AccentColor = Color.FromRgb(0x4F, 0x7C, 0xFF);
    private static readonly Color ErrorColor = Color.FromRgb(0xD3, 0x2F, 0x2F);
    private static readonly Color SuccessColor = Color.FromRgb(0x2E, 0x7D, 0x32);
    private static readonly Color MutedColor = Color.FromRgb(0x66, 0x66, 0x66);

    private readonly UpdateService _service;
    private readonly UpdateCheckResult _result;
    private readonly bool _forced;

    private TextBlock _statusText = null!;
    private ProgressBar _progress = null!;
    private TextBlock _progressText = null!;
    private Button? _btnDownloadPage;
    private Button? _btnSkip;
    private Button? _btnCancel;
    private Button _btnAutoUpdate = null!;

    private bool _allowClose;
    private Timer? _closeTimer;

    /// <summary>用户点击了"自动更新"且安装脚本已启动；宿主应据此退出应用交给脚本替换。</summary>
    public bool InstallRequested { get; private set; }

    public UpdateWindow(UpdateService service, UpdateCheckResult result)
    {
        _service = service;
        _result = result;
        _forced = result.Kind == UpdateKind.Forced;

        Title = _forced ? "Scroff 重要更新" : "Scroff 软件更新";
        Width = 480;
        SizeToContent = SizeToContent.Height;
        ResizeMode = ResizeMode.NoResize;
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        Topmost = true;
        ShowInTaskbar = false;

        Content = BuildLayout();
        Closing += OnClosingHandler;
        Closed += OnClosedHandler;
        _service.DownloadProgressChanged += OnDownloadProgress;
        _service.PhaseChanged += OnPhaseChanged;
    }

    #region 布局

    private UIElement BuildLayout()
    {
        var manifest = _result.Manifest;

        var root = new StackPanel { Margin = new Thickness(20) };

        // 标题
        root.Children.Add(new TextBlock
        {
            Text = _forced
                ? $"发现重要更新 {manifest?.Version}，必须更新后才能继续使用"
                : $"发现新版本 {manifest?.Version}",
            FontSize = 15,
            FontWeight = FontWeights.Bold,
            Foreground = new SolidColorBrush(_forced ? ErrorColor : AccentColor),
            TextWrapping = TextWrapping.Wrap,
            Margin = new Thickness(0, 0, 0, 6)
        });

        // 版本信息
        var sizeText = manifest is { FileSize: > 0 }
            ? $"（{manifest.FileSize / 1048576.0:0.0} MB）"
            : "";
        root.Children.Add(new TextBlock
        {
            Text = $"当前版本：{_result.LocalVersionText}    新版本：{manifest?.Version} {sizeText}",
            FontSize = 13,
            Foreground = new SolidColorBrush(MutedColor),
            Margin = new Thickness(0, 0, 0, 4)
        });

        // 更新说明（服务端填写了 changelog 才展示）
        var changelog = manifest?.Changelog;
        if (changelog is { Length: > 0 })
        {
            root.Children.Add(new TextBox
            {
                Text = changelog,
                IsReadOnly = true,
                TextWrapping = TextWrapping.Wrap,
                MaxHeight = 90,
                VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                Margin = new Thickness(0, 4, 0, 4)
            });
        }

        // 跳过提示（手动检查已跳过的版本时）
        if (_result.PreviouslySkipped)
        {
            root.Children.Add(new TextBlock
            {
                Text = "你此前已跳过该版本；本次为手动检查，仍可选择更新。",
                FontSize = 12,
                Foreground = new SolidColorBrush(MutedColor),
                Margin = new Thickness(0, 2, 0, 4)
            });
        }

        // 进度条 + 百分比
        _progress = new ProgressBar
        {
            Height = 6,
            Minimum = 0,
            Maximum = 100,
            Visibility = Visibility.Collapsed,
            Margin = new Thickness(0, 10, 0, 2)
        };
        root.Children.Add(_progress);

        _progressText = new TextBlock
        {
            FontSize = 12,
            Foreground = new SolidColorBrush(MutedColor),
            Visibility = Visibility.Collapsed,
            Margin = new Thickness(0, 0, 0, 2)
        };
        root.Children.Add(_progressText);

        // 状态文字
        _statusText = new TextBlock
        {
            FontSize = 12,
            TextWrapping = TextWrapping.Wrap,
            Margin = new Thickness(0, 6, 0, 2)
        };
        root.Children.Add(_statusText);

        // 按钮区
        var buttons = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            HorizontalAlignment = HorizontalAlignment.Right,
            Margin = new Thickness(0, 14, 0, 0)
        };

        if (_forced)
        {
            _btnAutoUpdate = MakeButton("立即更新", OnAutoUpdateClick);
            buttons.Children.Add(_btnAutoUpdate);
        }
        else
        {
            _btnDownloadPage = MakeButton("前往下载页面", OnDownloadPageClick);
            _btnAutoUpdate = MakeButton("自动更新", OnAutoUpdateClick);
            _btnSkip = MakeButton("跳过该版本", OnSkipClick);
            _btnCancel = MakeButton("取消", OnCancelClick);
            buttons.Children.Add(_btnDownloadPage);
            buttons.Children.Add(_btnAutoUpdate);
            buttons.Children.Add(_btnSkip);
            buttons.Children.Add(_btnCancel);
        }
        root.Children.Add(buttons);

        return root;
    }

    private static Button MakeButton(string text, RoutedEventHandler onClick)
    {
        var btn = new Button
        {
            Content = text,
            MinWidth = 96,
            Height = 30,
            Margin = new Thickness(8, 0, 0, 0)
        };
        btn.Click += onClick;
        return btn;
    }

    #endregion

    #region 交互

    private void OnDownloadPageClick(object sender, RoutedEventArgs e)
        => UpdateService.OpenDownloadPage();

    private void OnAutoUpdateClick(object sender, RoutedEventArgs e)
    {
        var manifest = _result.Manifest;
        if (manifest == null) return;

        SetButtonsEnabled(false);
        _progress.Visibility = Visibility.Visible;
        _progress.IsIndeterminate = true;
        _progressText.Visibility = Visibility.Visible;
        _progressText.Text = "准备下载…";
        SetStatus("正在后台下载更新包…", MutedColor);
        _service.DownloadAndInstall(manifest);
    }

    private void OnSkipClick(object sender, RoutedEventArgs e)
    {
        var version = _result.Manifest?.Version;
        if (version is { Length: > 0 })
            _service.SkipVersion(version);
        _allowClose = true;
        Close();
    }

    private void OnCancelClick(object sender, RoutedEventArgs e)
    {
        _allowClose = true;
        Close();
    }

    private void OnClosingHandler(object? sender, System.ComponentModel.CancelEventArgs e)
    {
        // 强制更新：关闭与取消一律禁用，直到安装流程启动
        if (!_allowClose) e.Cancel = true;
    }

    private void OnClosedHandler(object? sender, EventArgs e)
    {
        _service.DownloadProgressChanged -= OnDownloadProgress;
        _service.PhaseChanged -= OnPhaseChanged;
        _closeTimer?.Dispose();
    }

    private void SetButtonsEnabled(bool enabled)
    {
        _btnAutoUpdate.IsEnabled = enabled;
        if (_btnDownloadPage != null) _btnDownloadPage.IsEnabled = enabled;
        if (_btnSkip != null) _btnSkip.IsEnabled = enabled;
        if (_btnCancel != null) _btnCancel.IsEnabled = enabled;
    }

    private void OnDownloadProgress(DownloadProgress progress)
    {
        _progress.IsIndeterminate = progress.TotalBytes <= 0;
        _progress.Value = progress.Percent;
        _progressText.Text = progress.TotalBytes > 0
            ? $"{progress.Percent}%  {progress.BytesReceived / 1048576.0:0.0} MB / {progress.TotalBytes / 1048576.0:0.0} MB"
            : $"{progress.BytesReceived / 1048576.0:0.0} MB";
    }

    private void OnPhaseChanged(UpdatePhase phase, string? message)
    {
        switch (phase)
        {
            case UpdatePhase.Downloading:
                SetStatus("正在后台下载更新包…", MutedColor);
                break;

            case UpdatePhase.Verifying:
                _progress.IsIndeterminate = true;
                _progressText.Text = "";
                SetStatus("正在校验更新包完整性（大小 / SHA256）…", MutedColor);
                break;

            case UpdatePhase.Extracting:
                SetStatus("正在解压更新文件…", MutedColor);
                break;

            case UpdatePhase.Ready:
                if (_service.LaunchInstaller())
                {
                    InstallRequested = true;
                    _progress.Visibility = Visibility.Collapsed;
                    _progressText.Visibility = Visibility.Collapsed;
                    SetStatus("更新包就绪，正在准备重启安装…", SuccessColor);
                    // 给用户一点视觉反馈后关闭窗口；宿主检测 InstallRequested 后退出应用
                    _closeTimer = new Timer(_ => Dispatcher.BeginInvoke(new Action(() =>
                    {
                        _allowClose = true;
                        Close();
                    })), null, 900, Timeout.Infinite);
                }
                // LaunchInstaller 失败时自行发 Failed 事件，此处无需处理
                break;

            case UpdatePhase.Failed:
                _progress.Visibility = Visibility.Collapsed;
                _progressText.Visibility = Visibility.Collapsed;
                SetStatus("更新失败：" + (message ?? "未知错误") + "，可点击按钮重试。", ErrorColor);
                // 可选更新恢复全部按钮；强制更新按钮文案改为"重试更新"
                _btnAutoUpdate.Content = _forced ? "重试更新" : "自动更新";
                SetButtonsEnabled(true);
                break;
        }
    }

    private void SetStatus(string text, Color color)
    {
        _statusText.Text = text;
        _statusText.Foreground = new SolidColorBrush(color);
    }

    #endregion
}
