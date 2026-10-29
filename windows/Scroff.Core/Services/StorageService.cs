using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using Newtonsoft.Json;
using Newtonsoft.Json.Converters;
using Newtonsoft.Json.Linq;

namespace Scroff.Services;

/// <summary>
/// 持久化存储服务 - 使用 JSON 文件保存定时任务与历史记录。
/// 两个壳共用。JSON 库统一为 Newtonsoft.Json（net8 / net48 均可用）。
///
/// 向前兼容（最高优先级，绝不能让老机器任务丢失）：
///   schedules.json 历史上存在三种形态——
///     1) 更旧版本：含 "Time":"HH:mm:ss"（TimeSpan 字符串），无 Hour/Minute；
///     2) 现代版曾用 System.Text.Json 写出的同名字段；
///     3) 现版本：Hour + Minute。
///   Load 时统一把形态 1/2 的 Time 字段迁移为 Hour+Minute 并回写。
/// </summary>
public class StorageService
{
    private static readonly string DataDir = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
        "Scroff");
    private static readonly string DataFile = Path.Combine(DataDir, "schedules.json");
    private static readonly string HistoryFile = Path.Combine(DataDir, "history.json");
    private static readonly string InitMarker = Path.Combine(DataDir, ".initialized");
    private static readonly string LogFile = Path.Combine(DataDir, "scroff-debug.log");
    private static readonly string SettingsFile = Path.Combine(DataDir, "settings.json");

    /// <summary>历史记录最大保留条数（超出按时间顺序截断最早的）</summary>
    private const int MaxHistoryEntries = 500;
    private const int MaxWriteAttempts = 5;

    private static readonly JsonSerializerSettings JsonSettings = new()
    {
        Formatting = Formatting.Indented,
        Converters = { new StringEnumConverter() },
        NullValueHandling = NullValueHandling.Ignore
    };

    // 进程级文件锁，防止同一进程内并发读写冲突
    private static readonly object _fileLock = new();

    public StorageService()
    {
        Directory.CreateDirectory(DataDir);
    }

    public bool IsFirstRun => !File.Exists(InitMarker);

    public void MarkInitialized()
    {
        try { File.WriteAllText(InitMarker, DateTime.Now.ToString("O")); }
        catch { /* 标记失败不影响主流程 */ }
    }

    public List<ScheduleItem> Load()
    {
        if (!File.Exists(DataFile))
        {
            Log("Load: schedules.json 不存在，返回空列表");
            return new List<ScheduleItem>();
        }

        lock (_fileLock)
        {
            try
            {
                string json;
                using (var stream = new FileStream(DataFile, FileMode.Open, FileAccess.Read, FileShare.Read))
                using (var reader = new StreamReader(stream, new UTF8Encoding(false)))
                {
                    json = reader.ReadToEnd();
                }

                // 旧版 "Time":"07:50:00" → Hour/Minute 迁移并回写
                string migratedJson = MigrateLegacyTimeField(json);
                bool migrated = !ReferenceEquals(migratedJson, json) && migratedJson != json;
                if (migrated)
                {
                    Log("Load: 检测到旧版数据格式，已将 Time 字段迁移到 Hour+Minute 并回写 schedules.json");
                    TryWriteFile(DataFile, migratedJson);
                }

                var result = JsonConvert.DeserializeObject<List<ScheduleItem>>(migratedJson, JsonSettings);
                Log($"Load: 成功加载 {(result?.Count ?? 0)} 条任务" + (migrated ? "（已迁移）" : ""));
                return result ?? new List<ScheduleItem>();
            }
            catch (Exception ex)
            {
                Log("Load FAIL: " + ex.GetType().Name + ": " + ex.Message);
                return new List<ScheduleItem>(); // 加载失败不击穿应用
            }
        }
    }

    /// <summary>
    /// 把旧版每条记录的 "Time":"HH:mm:ss" 迁移为 Hour + Minute；已是新格式则原样返回。
    /// </summary>
    private static string MigrateLegacyTimeField(string json)
    {
        if (string.IsNullOrEmpty(json)) return json;
        try
        {
            var arr = JArray.Parse(json);
            bool changed = false;
            foreach (var item in arr)
            {
                if (item.Type != JTokenType.Object) continue;
                bool hasHour = item["Hour"] != null || item["hour"] != null;
                bool hasMinute = item["Minute"] != null || item["minute"] != null;
                if (hasHour && hasMinute) continue;

                var timeToken = item["Time"];
                if (timeToken == null || timeToken.Type != JTokenType.String) continue;

                if (TimeSpan.TryParse(timeToken.ToString(), out var ts))
                {
                    item["Hour"] = ts.Hours;
                    item["Minute"] = ts.Minutes;
                    changed = true;
                    Log($"迁移任务 '{item["Name"]}'：Time='{timeToken}' → Hour={ts.Hours}, Minute={ts.Minutes}");
                }
            }
            return changed ? arr.ToString(Formatting.Indented) : json;
        }
        catch (Exception ex)
        {
            Log("MigrateLegacyTimeField 解析失败，跳过迁移: " + ex.Message);
            return json;
        }
    }

    public void Save(IEnumerable<ScheduleItem> schedules)
    {
        string json;
        lock (_fileLock)
        {
            json = JsonConvert.SerializeObject(schedules, JsonSettings);
        }
        WriteWithRetry(DataFile, json, "Save");
    }

    public List<HistoryEntry> LoadHistory()
    {
        if (!File.Exists(HistoryFile)) return new List<HistoryEntry>();

        lock (_fileLock)
        {
            try
            {
                using var stream = new FileStream(HistoryFile, FileMode.Open, FileAccess.Read, FileShare.Read);
                using var reader = new StreamReader(stream, new UTF8Encoding(false));
                {
                    var json = reader.ReadToEnd();
                    var result = JsonConvert.DeserializeObject<List<HistoryEntry>>(json, JsonSettings);
                    return result ?? new List<HistoryEntry>();
                }
            }
            catch
            {
                return new List<HistoryEntry>(); // 历史文件损坏不击穿应用
            }
        }
    }

    /// <summary>追加一条历史记录（自动按 500 条上限截断）</summary>
    public void AppendHistory(HistoryEntry entry)
    {
        var list = LoadHistory();
        list.Add(entry);
        if (list.Count > MaxHistoryEntries)
        {
            list = list.Skip(list.Count - MaxHistoryEntries).ToList();
        }
        SaveHistory(list);
    }

    public void SaveHistory(IEnumerable<HistoryEntry> history)
    {
        string json;
        lock (_fileLock)
        {
            json = JsonConvert.SerializeObject(history, JsonSettings);
        }
        WriteWithRetry(HistoryFile, json, "SaveHistory");
    }

    public void ClearHistory()
    {
        lock (_fileLock)
        {
            try
            {
                if (File.Exists(HistoryFile)) File.Delete(HistoryFile);
            }
            catch { /* 清空失败不影响 UI 状态 */ }
        }
    }

    /// <summary>加载应用设置。文件不存在或损坏时返回默认值（首次运行会落盘默认）。</summary>
    public AppSettings LoadSettings()
    {
        if (!File.Exists(SettingsFile))
        {
            var defaults = AppSettings.CreateDefault();
            try { SaveSettings(defaults); } catch { }
            return defaults;
        }

        lock (_fileLock)
        {
            try
            {
                using var stream = new FileStream(SettingsFile, FileMode.Open, FileAccess.Read, FileShare.Read);
                using var reader = new StreamReader(stream, new UTF8Encoding(false));
                {
                    var result = JsonConvert.DeserializeObject<AppSettings>(reader.ReadToEnd(), JsonSettings);
                    return result ?? AppSettings.CreateDefault();
                }
            }
            catch
            {
                return AppSettings.CreateDefault();
            }
        }
    }

    public void SaveSettings(AppSettings settings)
    {
        string json;
        lock (_fileLock)
        {
            try { json = JsonConvert.SerializeObject(settings, JsonSettings); }
            catch (Exception ex)
            {
                Log("SaveSettings serialize FAIL: " + ex.Message);
                return;
            }
        }
        WriteWithRetry(SettingsFile, json, "SaveSettings");
    }

    /// <summary>带重试的文件写入：处理文件被短时占用 / 杀软扫描锁。FileShare.Read 允许其他进程同时读。</summary>
    private static void WriteWithRetry(string path, string json, string tag)
    {
        for (int attempt = 1; attempt <= MaxWriteAttempts; attempt++)
        {
            try
            {
                TryWriteFile(path, json);
                return;
            }
            catch (Exception ex) when (attempt < MaxWriteAttempts &&
                                       (ex is IOException || ex is UnauthorizedAccessException))
            {
                Log($"{tag} retry {attempt}: {ex.GetType().Name}: {ex.Message}");
                System.Threading.Thread.Sleep(50 * attempt);
            }
            catch (Exception ex)
            {
                Log($"{tag} FAIL: {ex.GetType().Name}: {ex.Message}");
                throw;
            }
        }
    }

    private static void TryWriteFile(string path, string json)
    {
        using var stream = new FileStream(path, FileMode.Create, FileAccess.Write, FileShare.Read);
        using var writer = new StreamWriter(stream, new UTF8Encoding(false));
        writer.Write(json);
        writer.Flush();
    }

    private static void Log(string message)
    {
        try
        {
            File.AppendAllText(LogFile,
                $"[{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff}] {message}{Environment.NewLine}",
                new UTF8Encoding(false));
        }
        catch { }
    }
}

/// <summary>
/// 应用设置：网络检测目标等可由用户调整的运行时参数
/// </summary>
public class AppSettings
{
    /// <summary>
    /// 网络"已恢复"判断的 Ping 目标。内网环境建议填内网主机 IP（如 192.168.0.236），
    /// 公网环境可填 8.8.8.8 / 114.114.114.114。
    /// </summary>
    public string PingTarget { get; set; } = "192.168.0.236";

    /// <summary>Ping 超时（毫秒）</summary>
    public int PingTimeoutMs { get; set; } = 3000;

    /// <summary>检测轮询间隔（秒）</summary>
    public int PollIntervalSeconds { get; set; } = 10;

    public static AppSettings CreateDefault() => new()
    {
        PingTarget = "192.168.0.236",
        PingTimeoutMs = 3000,
        PollIntervalSeconds = 10
    };
}
