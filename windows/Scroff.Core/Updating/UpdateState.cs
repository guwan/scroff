using System;
using System.IO;
using Newtonsoft.Json;
using Newtonsoft.Json.Converters;

namespace Scroff.Updating;

/// <summary>
/// 更新相关文件路径集中管理。全部位于 %AppData%\Scroff 下，避免写安装目录触发 UAC。
/// </summary>
internal static class UpdatePaths
{
    private static readonly string DataDir = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Scroff");

    /// <summary>更新工作根目录：%AppData%\Scroff\update</summary>
    public static readonly string Root = Path.Combine(DataDir, "update");
    public static readonly string DownloadDir = Path.Combine(Root, "download");
    public static readonly string StagingDir = Path.Combine(Root, "staging");
    public static readonly string InstallerCmd = Path.Combine(Root, "install.cmd");
    public static readonly string InstallLog = Path.Combine(Root, "install.log");
    public static readonly string OkMarker = Path.Combine(Root, "last-install.ok");
    public static readonly string FailMarker = Path.Combine(Root, "last-install.fail");
    public static readonly string StateFile = Path.Combine(DataDir, "update-state.json");
    public static readonly string LogFile = Path.Combine(DataDir, "update.log");

    public static void EnsureRoot() => Directory.CreateDirectory(Root);
}

/// <summary>
/// 更新状态持久化模型（%AppData%\Scroff\update-state.json）：
/// 本地版本缓存、最近检查时间、被跳过的版本等。
/// </summary>
public sealed class UpdateState
{
    /// <summary>最近一次成功发起版本检查的时间</summary>
    public DateTime? LastCheckTime { get; set; }

    /// <summary>本地版本缓存（诊断用，每次检查时刷新）</summary>
    public string? LastLocalVersion { get; set; }

    /// <summary>最近一次从服务端获取到的版本号</summary>
    public string? LastKnownRemoteVersion { get; set; }

    /// <summary>用户选择"跳过该版本"的版本号（仅可选更新允许跳过）</summary>
    public string? SkippedVersion { get; set; }
}

/// <summary>UpdateState 的读写器。损坏/缺失一律回退默认值，绝不击穿主流程。</summary>
public static class UpdateStateStore
{
    private static readonly object FileLock = new();
    private const int MaxWriteAttempts = 3;

    private static readonly JsonSerializerSettings JsonSettings = new()
    {
        Formatting = Formatting.Indented,
        Converters = { new StringEnumConverter() },
        NullValueHandling = NullValueHandling.Ignore
    };

    public static UpdateState Load()
    {
        if (!File.Exists(UpdatePaths.StateFile)) return new UpdateState();
        lock (FileLock)
        {
            try
            {
                using var stream = new FileStream(UpdatePaths.StateFile, FileMode.Open, FileAccess.Read, FileShare.Read);
                using var reader = new StreamReader(stream);
                var result = JsonConvert.DeserializeObject<UpdateState>(reader.ReadToEnd(), JsonSettings);
                return result ?? new UpdateState();
            }
            catch (Exception ex)
            {
                UpdateService.Log("UpdateState.Load FAIL: " + ex.Message);
                return new UpdateState();
            }
        }
    }

    public static void Save(UpdateState state)
    {
        lock (FileLock)
        {
            for (int attempt = 1; attempt <= MaxWriteAttempts; attempt++)
            {
                try
                {
                    var json = JsonConvert.SerializeObject(state, JsonSettings);
                    File.WriteAllText(UpdatePaths.StateFile, json);
                    return;
                }
                catch (Exception ex) when (attempt < MaxWriteAttempts &&
                                           (ex is IOException || ex is UnauthorizedAccessException))
                {
                    UpdateService.Log($"UpdateState.Save retry {attempt}: {ex.Message}");
                    System.Threading.Thread.Sleep(80 * attempt);
                }
                catch (Exception ex)
                {
                    UpdateService.Log("UpdateState.Save FAIL: " + ex.Message);
                    return;
                }
            }
        }
    }
}
