using System;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Net.Http;
using System.Reflection;
using System.Security.Cryptography;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Threading;

// UseWindowsForms 使 WinForms 类型进入隐式命名空间，与 System.Threading.Timer 歧义
using Timer = System.Threading.Timer;

namespace Scroff.Updating;

public enum UpdateKind
{
    /// <summary>已是最新 / 远端不比本地新</summary>
    UpToDate,
    /// <summary>小版本或特性版本差异：可选更新（允许跳过）</summary>
    Optional,
    /// <summary>大版本差异：强制更新（无跳过权限）</summary>
    Forced,
    /// <summary>检查本身失败（网络/接口异常）</summary>
    CheckFailed
}

public enum UpdatePhase
{
    Idle, Checking, Downloading, Verifying, Extracting, Ready, Failed
}

/// <summary>一次版本检查的结果（UI 线程投递）。</summary>
public sealed class UpdateCheckResult
{
    public UpdateKind Kind { get; set; }
    public RemoteManifest? Manifest { get; set; }
    public string LocalVersionText { get; set; } = "";
    /// <summary>该远端版本此前被用户跳过过</summary>
    public bool PreviouslySkipped { get; set; }
    /// <summary>是否由用户手动触发（托盘菜单），用于决定失败/最新提示方式</summary>
    public bool IsManual { get; set; }
    public string? ErrorMessage { get; set; }
}

/// <summary>下载进度（UI 线程投递）。</summary>
public sealed class DownloadProgress
{
    public long BytesReceived { get; init; }
    public long TotalBytes { get; init; }
    public int Percent { get; init; }
}

/// <summary>
/// 自动更新服务：定时检查（每日 12:30 + 托盘手动触发）、版本比较、
/// 后台下载（重试 + SHA256/大小/zip 完整性校验）、解压暂存、
/// 生成安装脚本并退出应用由脚本完成替换与重启。
/// 所有事件均已投递到 UI 线程；所有异常就地吞掉并记录，绝不击穿主流程。
/// </summary>
public sealed class UpdateService : IDisposable
{
    private readonly Dispatcher _dispatcher;
    private readonly HttpClient _http;
    private Timer? _timer;
    private UpdateState _state = new();
    private int _checking;
    private int _downloading;
    private bool _disposed;

    /// <summary>版本检查完成（含最新/失败结果，供托盘气泡与弹窗使用）</summary>
    public event Action<UpdateCheckResult>? CheckCompleted;

    /// <summary>下载进度</summary>
    public event Action<DownloadProgress>? DownloadProgressChanged;

    /// <summary>下载链路阶段变化（弹窗状态文字）</summary>
    public event Action<UpdatePhase, string?>? PhaseChanged;

    /// <summary>启动期发现上次安装失败的降级提示</summary>
    public event Action<string>? StartupWarning;

    public UpdateService(Dispatcher dispatcher)
    {
        _dispatcher = dispatcher ?? throw new ArgumentNullException(nameof(dispatcher));
        _http = new HttpClient { Timeout = Timeout.InfiniteTimeSpan };
    }

    #region 日志

    internal static void Log(string message)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(UpdatePaths.LogFile)!);
            File.AppendAllText(UpdatePaths.LogFile,
                $"[{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff}] {message}{Environment.NewLine}");
        }
        catch { /* 日志失败不影响主流程 */ }
    }

    #endregion

    #region 调度与初始化

    /// <summary>启动更新模块：清理上次安装残留、补检错过的今日检查、安排下一个 12:30 定时器。</summary>
    public void Initialize()
    {
        CleanupInstallArtifacts();
        _state = UpdateStateStore.Load();

        var due = UntilNextCheck(DateTime.Now);
        _timer = new Timer(OnTimerTick, null, due, Timeout.InfiniteTimeSpan);
        Log($"Initialize: 下次定时检查 {DateTime.Now + due:yyyy-MM-dd HH:mm:ss}");

        // 补检：应用启动时已过今日检查点、且今天尚未检查过 → 延迟 15 秒补一次（避开启动高峰）
        var now = DateTime.Now;
        var todayCheck = now.Date + UpdateConfig.CheckTimeOfDay;
        if (now >= todayCheck && (_state.LastCheckTime ?? DateTime.MinValue) < todayCheck)
        {
            Task.Run(async () =>
            {
                try
                {
                    await Task.Delay(TimeSpan.FromSeconds(15));
                    await CheckCoreAsync(manual: false);
                }
                catch { }
            });
        }
    }

    private static TimeSpan UntilNextCheck(DateTime now)
    {
        var today = now.Date + UpdateConfig.CheckTimeOfDay;
        return now < today ? today - now : today.AddDays(1) - now;
    }

    private void OnTimerTick(object? state)
    {
        try
        {
            var _ = CheckCoreAsync(manual: false);
        }
        catch (Exception ex)
        {
            Log("OnTimerTick FAIL: " + ex.Message);
        }
        finally
        {
            try { _timer?.Change(UntilNextCheck(DateTime.Now), Timeout.InfiniteTimeSpan); }
            catch { }
        }
    }

    /// <summary>手动触发检查（托盘「检查更新」）。结果通过 CheckCompleted 事件（UI 线程）返回。</summary>
    public void CheckNow() => Task.Run(async () =>
    {
        try { await CheckCoreAsync(manual: true); }
        catch (Exception ex) { Log("CheckNow FAIL: " + ex.Message); }
    });

    /// <summary>用户选择"跳过该版本"（仅可选更新场景）。</summary>
    public void SkipVersion(string version)
    {
        _state.SkippedVersion = version;
        UpdateStateStore.Save(_state);
        Log("用户跳过版本: " + version);
    }

    /// <summary>打开人工下载页面（浏览器）。</summary>
    public static void OpenDownloadPage()
    {
        try
        {
            Process.Start(new ProcessStartInfo
            {
                FileName = UpdateConfig.DownloadPageUrl,
                UseShellExecute = true
            });
        }
        catch (Exception ex)
        {
            Log("OpenDownloadPage FAIL: " + ex.Message);
        }
    }

    #endregion

    #region 版本检查

    private async Task CheckCoreAsync(bool manual)
    {
        if (Interlocked.Exchange(ref _checking, 1) == 1) return;
        try
        {
            Log($"Check begin (manual={manual})");
            var json = await GetStringWithRetryAsync(UpdateConfig.DetailUrl, UpdateConfig.CheckMaxAttempts);
            _state.LastCheckTime = DateTime.Now;
            _state.LastLocalVersion = VersionHelper.GetLocalVersionText();

            if (json == null)
            {
                UpdateStateStore.Save(_state);
                Log("Check FAIL: 服务器不可达（已重试）");
                RaisePhase(UpdatePhase.Failed, "无法连接更新服务器");
                if (manual)
                {
                    RaiseCheckCompleted(new UpdateCheckResult
                    {
                        Kind = UpdateKind.CheckFailed,
                        LocalVersionText = _state.LastLocalVersion,
                        IsManual = true,
                        ErrorMessage = "无法连接更新服务器，请检查网络后重试"
                    });
                }
                return;
            }

            var manifest = RemoteManifest.Parse(json, UpdateConfig.ServerBase);
            _state.LastKnownRemoteVersion = manifest?.Version;
            UpdateStateStore.Save(_state);

            if (manifest == null)
            {
                Log("Check FAIL: 版本信息解析失败");
                RaisePhase(UpdatePhase.Failed, "版本信息解析失败");
                if (manual)
                {
                    RaiseCheckCompleted(new UpdateCheckResult
                    {
                        Kind = UpdateKind.CheckFailed,
                        LocalVersionText = _state.LastLocalVersion,
                        IsManual = true,
                        ErrorMessage = "服务器版本信息格式异常"
                    });
                }
                return;
            }

            var local = VersionHelper.GetLocalVersion();
            var kind = VersionHelper.Determine(local, manifest.Triple);
            Log($"Check: local={local} remote={manifest.Version} kind={kind}");

            bool skipped = kind == UpdateKind.Optional &&
                           string.Equals(_state.SkippedVersion, manifest.Version, StringComparison.OrdinalIgnoreCase);

            // 定时静默检查：被跳过的可选更新不打扰；手动检查始终反馈
            if (kind == UpdateKind.Optional && skipped && !manual)
            {
                RaisePhase(UpdatePhase.Idle);
                return;
            }

            RaisePhase(UpdatePhase.Idle);
            RaiseCheckCompleted(new UpdateCheckResult
            {
                Kind = kind,
                Manifest = manifest,
                LocalVersionText = _state.LastLocalVersion,
                PreviouslySkipped = skipped,
                IsManual = manual
            });
        }
        catch (Exception ex)
        {
            Log("Check FAIL: " + ex.GetType().Name + ": " + ex.Message);
            RaisePhase(UpdatePhase.Failed, ex.Message);
            if (manual)
            {
                RaiseCheckCompleted(new UpdateCheckResult
                {
                    Kind = UpdateKind.CheckFailed,
                    LocalVersionText = VersionHelper.GetLocalVersionText(),
                    IsManual = true,
                    ErrorMessage = "检查更新失败：" + ex.Message
                });
            }
        }
        finally
        {
            Interlocked.Exchange(ref _checking, 0);
        }
    }

    private async Task<string?> GetStringWithRetryAsync(string url, int attempts)
    {
        for (int i = 1; i <= attempts; i++)
        {
            try
            {
                using var cts = new CancellationTokenSource(UpdateConfig.CheckHttpTimeout);
                using var resp = await _http.GetAsync(url, cts.Token);
                resp.EnsureSuccessStatusCode();
                return await resp.Content.ReadAsStringAsync();
            }
            catch (Exception ex)
            {
                Log($"Check attempt {i}/{attempts} FAIL: {ex.Message}");
                if (i >= attempts) return null;
                await Task.Delay(UpdateConfig.RetryBackoffMs * i);
            }
        }
        return null;
    }

    #endregion

    #region 下载 / 校验 / 安装

    /// <summary>
    /// 后台下载更新包 → 校验 → 解压暂存 → 就绪（Ready）。
    /// 就绪后由弹窗调用 <see cref="LaunchInstaller"/> 完成交换。
    /// 失败通过 PhaseChanged(Failed, msg) 报告，不抛异常。
    /// </summary>
    public void DownloadAndInstall(RemoteManifest manifest)
    {
        if (manifest == null || string.IsNullOrEmpty(manifest.DownloadUrl))
        {
            RaisePhase(UpdatePhase.Failed, "更新包下载地址缺失");
            return;
        }
        if (Interlocked.Exchange(ref _downloading, 1) == 1) return;

        Task.Run(async () =>
        {
            var zipPath = Path.Combine(UpdatePaths.DownloadDir, "Scroff-" + manifest.Version + ".zip");
            try
            {
                Directory.CreateDirectory(UpdatePaths.DownloadDir);
                RaisePhase(UpdatePhase.Downloading);

                var downloadOk = false;
                Exception? lastError = null;
                for (int attempt = 1; attempt <= UpdateConfig.DownloadMaxAttempts; attempt++)
                {
                    try
                    {
                        await DownloadFileAsync(manifest.DownloadUrl!, zipPath, manifest);
                        downloadOk = true;
                        break;
                    }
                    catch (Exception ex)
                    {
                        lastError = ex;
                        Log($"Download attempt {attempt}/{UpdateConfig.DownloadMaxAttempts} FAIL: {ex.Message}");
                        if (attempt < UpdateConfig.DownloadMaxAttempts)
                            await Task.Delay(UpdateConfig.RetryBackoffMs * attempt);
                    }
                }
                if (!downloadOk)
                {
                    RaisePhase(UpdatePhase.Failed, "下载失败：" + (lastError?.Message ?? "未知错误"));
                    return;
                }

                RaisePhase(UpdatePhase.Verifying);
                var verifyError = VerifyPackage(zipPath, manifest);
                if (verifyError != null)
                {
                    Log("Verify FAIL: " + verifyError);
                    RaisePhase(UpdatePhase.Failed, "完整性校验未通过：" + verifyError);
                    return;
                }

                RaisePhase(UpdatePhase.Extracting);
                CleanDir(UpdatePaths.StagingDir);
                ZipFile.ExtractToDirectory(zipPath, UpdatePaths.StagingDir);
                if (!File.Exists(Path.Combine(UpdatePaths.StagingDir, "Scroff.exe")))
                {
                    RaisePhase(UpdatePhase.Failed, "更新包内缺少主程序 Scroff.exe");
                    return;
                }

                try { File.Delete(zipPath); } catch { }
                Log("Download+verify OK: " + manifest.Version + " → staging 就绪");
                RaisePhase(UpdatePhase.Ready);
            }
            catch (Exception ex)
            {
                Log("Download FAIL: " + ex.GetType().Name + ": " + ex.Message);
                RaisePhase(UpdatePhase.Failed, ex.Message);
            }
            finally
            {
                Interlocked.Exchange(ref _downloading, 0);
            }
        });
    }

    private async Task DownloadFileAsync(string url, string destPath, RemoteManifest manifest)
    {
        using var cts = new CancellationTokenSource(UpdateConfig.DownloadTimeout);
        using var resp = await _http.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, cts.Token);
        resp.EnsureSuccessStatusCode();
        var total = resp.Content.Headers.ContentLength ?? (manifest.FileSize > 0 ? manifest.FileSize : 0);

        using var src = await resp.Content.ReadAsStreamAsync();
        using var output = File.Create(destPath);
        var buffer = new byte[81920];
        int read;
        long received = 0;
        int lastPercent = -1;
        while ((read = await src.ReadAsync(buffer, 0, buffer.Length, cts.Token)) > 0)
        {
            await output.WriteAsync(buffer, 0, read, cts.Token);
            received += read;
            int percent = total > 0 ? (int)(received * 100 / total) : 0;
            if (percent != lastPercent)
            {
                lastPercent = percent;
                var p = new DownloadProgress { BytesReceived = received, TotalBytes = total, Percent = percent };
                // DispatcherOperation 可等待，赋 discard 消除 CS4014
                _ = _dispatcher.BeginInvoke(new Action(() => DownloadProgressChanged?.Invoke(p)));
            }
        }
    }

    /// <summary>完整性校验：精确大小 → SHA256/MD5（按长度识别）→ zip 结构。返回 null 表示通过。</summary>
    private static string? VerifyPackage(string filePath, RemoteManifest manifest)
    {
        try
        {
            var fi = new FileInfo(filePath);
            if (!fi.Exists) return "文件不存在";
            if (manifest.FileSize > 0 && fi.Length != manifest.FileSize)
                return $"文件大小不符（期望 {manifest.FileSize} 字节，实际 {fi.Length} 字节）";

            var checksum = manifest.Checksum?.Trim();
            if (checksum != null && checksum.Length > 0)
            {
                using var hasher = checksum.Length == 32 ? (HashAlgorithm)MD5.Create() : SHA256.Create();
                var hash = hasher.ComputeHash(File.ReadAllBytes(filePath));
                var hex = BitConverter.ToString(hash).Replace("-", "").ToLowerInvariant();
                if (!string.Equals(hex, checksum.ToLowerInvariant(), StringComparison.Ordinal))
                    return "哈希值不匹配";
            }

            using var zip = ZipFile.OpenRead(filePath);
            if (zip.Entries.Count == 0) return "压缩包为空";
            return null;
        }
        catch (Exception ex)
        {
            return "压缩包无法读取: " + ex.Message;
        }
    }

    /// <summary>写安装脚本并启动（隐藏窗口）。脚本等待本进程退出后覆盖安装目录并重启应用。</summary>
    public bool LaunchInstaller()
    {
        try
        {
            UpdatePaths.EnsureRoot();
            WriteInstallerScript();
            Process.Start(new ProcessStartInfo
            {
                FileName = "cmd.exe",
                Arguments = "/c \"" + UpdatePaths.InstallerCmd + "\"",
                CreateNoWindow = true,
                UseShellExecute = false,
                WindowStyle = ProcessWindowStyle.Hidden
            });
            Log("安装脚本已启动");
            return true;
        }
        catch (Exception ex)
        {
            Log("LaunchInstaller FAIL: " + ex.Message);
            RaisePhase(UpdatePhase.Failed, "启动安装程序失败：" + ex.Message);
            return false;
        }
    }

    /// <summary>
    /// 生成 install.cmd：等待 Scroff.exe 退出（最长 120 秒）→ xcopy 覆盖安装目录 →
    /// 写结果标记 → 重启应用 → 自删除。纯 ASCII + goto 结构，规避 cmd 解析坑。
    /// </summary>
    private static void WriteInstallerScript()
    {
        string staging = UpdatePaths.StagingDir;
        string target = GetInstallDir();
        string exeName = Process.GetCurrentProcess().ProcessName + ".exe";

        var lines = new[]
        {
            "@echo off",
            "setlocal",
            "set \"STAGING=" + staging + "\"",
            "set \"TARGET=" + target + "\"",
            "set \"APPNAME=" + exeName + "\"",
            "set /a waited=0",
            ":waitloop",
            "tasklist /FI \"IMAGENAME eq %APPNAME%\" 2>nul | find /I \"%APPNAME%\" >nul",
            "if errorlevel 1 goto doupdate",
            "if %waited% GEQ 120 goto doupdate",
            "ping -n 2 127.0.0.1 >nul",
            "set /a waited=waited+1",
            "goto waitloop",
            ":doupdate",
            "xcopy /E /Y /I /Q \"%STAGING%\" \"%TARGET%\" >nul 2>>\"" + UpdatePaths.InstallLog + "\"",
            "if errorlevel 1 goto fail",
            "rd /S /Q \"%STAGING%\"",
            "type nul > \"" + UpdatePaths.OkMarker + "\"",
            "start \"\" \"%TARGET%\\%APPNAME%\"",
            "goto cleanup",
            ":fail",
            "type nul > \"" + UpdatePaths.FailMarker + "\"",
            "start \"\" \"%TARGET%\\%APPNAME%\"",
            ":cleanup",
            "del \"%~f0\""
        };
        File.WriteAllText(UpdatePaths.InstallerCmd, string.Join(Environment.NewLine, lines));
    }

    private static string GetInstallDir()
    {
        var exePath = Assembly.GetEntryAssembly()?.Location;
        if (!string.IsNullOrEmpty(exePath))
        {
            var dir = Path.GetDirectoryName(exePath);
            if (!string.IsNullOrEmpty(dir)) return dir;
        }
        return AppContext.BaseDirectory;
    }

    /// <summary>启动期清理：处理上次安装成功/失败标记与残留的下载/暂存目录。</summary>
    private void CleanupInstallArtifacts()
    {
        try
        {
            if (File.Exists(UpdatePaths.OkMarker))
            {
                File.Delete(UpdatePaths.OkMarker);
                Log("上次自动更新安装成功");
            }
            else if (File.Exists(UpdatePaths.FailMarker))
            {
                File.Delete(UpdatePaths.FailMarker);
                Log("上次自动更新安装失败（已回退旧版本继续运行）");
                RaiseStartupWarning("上次自动更新未完成，已继续使用当前版本。将在下次检查时自动重试。");
            }

            CleanDir(UpdatePaths.StagingDir);
            CleanDir(UpdatePaths.DownloadDir);
        }
        catch (Exception ex)
        {
            Log("CleanupInstallArtifacts FAIL: " + ex.Message);
        }
    }

    private static void CleanDir(string dir)
    {
        try
        {
            if (Directory.Exists(dir)) Directory.Delete(dir, true);
        }
        catch { /* 残留不影响主流程 */ }
    }

    #endregion

    #region 事件投递（全部转 UI 线程）

    private void RaiseCheckCompleted(UpdateCheckResult result)
        => _dispatcher.BeginInvoke(new Action(() => CheckCompleted?.Invoke(result)));

    private void RaisePhase(UpdatePhase phase, string? message = null)
        => _dispatcher.BeginInvoke(new Action(() => PhaseChanged?.Invoke(phase, message)));

    private void RaiseStartupWarning(string message)
        => _dispatcher.BeginInvoke(new Action(() => StartupWarning?.Invoke(message)));

    #endregion

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        try { _timer?.Dispose(); } catch { }
        try { _http.Dispose(); } catch { }
    }
}
