using System;

namespace Scroff.Updating;

/// <summary>
/// 自动更新配置。平台差异（更新源地址）由编译目标自动区分：
///   net48 壳 → Win7 包（files/27）；net8 壳 → Win10 包（files/28）。
/// </summary>
public static class UpdateConfig
{
    public const string ServerBase = "http://192.168.10.49";

#if NETFRAMEWORK
    /// <summary>版本信息接口（Win7）</summary>
    public static string DetailUrl => ServerBase + "/api/files/27/detail";
    /// <summary>人工下载页（Win7）</summary>
    public static string DownloadPageUrl => ServerBase + "/downloads/27";
#else
    /// <summary>版本信息接口（Win10/11）</summary>
    public static string DetailUrl => ServerBase + "/api/files/28/detail";
    /// <summary>人工下载页（Win10/11）</summary>
    public static string DownloadPageUrl => ServerBase + "/downloads/28";
#endif

    /// <summary>每日定时检查时刻（默认 12:30）</summary>
    public static readonly TimeSpan CheckTimeOfDay = new(12, 30, 0);

    /// <summary>版本检查失败重试次数（含首次）</summary>
    public const int CheckMaxAttempts = 3;

    /// <summary>更新包下载失败重试次数（含首次）</summary>
    public const int DownloadMaxAttempts = 3;

    /// <summary>单次版本检查 HTTP 超时</summary>
    public static readonly TimeSpan CheckHttpTimeout = TimeSpan.FromSeconds(15);

    /// <summary>单次更新包下载总超时</summary>
    public static readonly TimeSpan DownloadTimeout = TimeSpan.FromMinutes(5);

    /// <summary>重试基础退避（第 n 次重试等待 n × 该值）</summary>
    public const int RetryBackoffMs = 2000;
}
