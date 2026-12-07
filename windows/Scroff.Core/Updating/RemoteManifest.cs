using Newtonsoft.Json.Linq;

namespace Scroff.Updating;

/// <summary>
/// 从文件服务详情接口解析出的远端版本清单。
/// 实测接口返回结构（http://192.168.10.49/api/files/{id}/detail）：
///   data.version / data.latestVersion.version → 版本号 "x.y.z"
///   data.latestVersion.fileSize / data.fileSize → 精确字节数
///   data.latestVersion.checksum / data.checksum → SHA256（64位hex）
///   data.latestVersion.downloadUrl / data.downloadUrl → 相对路径，如 /api/files/28/versions/19/download
/// </summary>
public sealed class RemoteManifest
{
    public string Version { get; init; } = "";
    public VersionTriple Triple { get; init; }
    public string? DownloadUrl { get; init; }
    public long FileSize { get; init; }
    public string? Checksum { get; init; }
    public string? Changelog { get; init; }
    public int FileId { get; init; }

    public static RemoteManifest? Parse(string json, string serverBase)
    {
        try
        {
            var root = JObject.Parse(json);
            var data = root["data"] as JObject;
            if (data == null) return null;

            string? version =
                Str(data["version"]) ??
                Str(data["latestVersion"]?["version"]) ??
                Str(data["currentVersion"]);
            // net48 引用程序集无可空性标注，IsNullOrWhiteSpace 的流收窄不可靠，必须显式判 null
            if (version == null || string.IsNullOrWhiteSpace(version)) return null;
            if (!VersionTriple.TryParse(version, out var triple)) return null;

            string? downloadUrl;
            var rawUrl =
                Str(data["latestVersion"]?["downloadUrl"]) ??
                Str(data["downloadUrl"]);
            if (rawUrl != null && rawUrl.StartsWith("/"))
                downloadUrl = serverBase.TrimEnd('/') + rawUrl;
            else
                downloadUrl = rawUrl;

            long fileSize = (long?)(data["latestVersion"]?["fileSize"] ?? data["fileSize"]) ?? 0;

            return new RemoteManifest
            {
                Version = version.Trim(),
                Triple = triple,
                DownloadUrl = downloadUrl,
                FileSize = fileSize,
                Checksum =
                    Str(data["latestVersion"]?["checksum"]) ??
                    Str(data["checksum"]),
                Changelog = Str(data["latestVersion"]?["changelog"]),
                FileId = (int?)data["id"] ?? 0
            };
        }
        catch (System.Exception ex)
        {
            UpdateService.Log("RemoteManifest.Parse FAIL: " + ex.Message);
            return null;
        }
    }

    private static string? Str(JToken? token)
    {
        var s = token?.ToString();
        return string.IsNullOrWhiteSpace(s) ? null : s;
    }
}
