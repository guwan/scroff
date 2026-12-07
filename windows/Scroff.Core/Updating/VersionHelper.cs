using System;
using System.Reflection;

namespace Scroff.Updating;

/// <summary>不可变的三段版本号（x.y.z），提供解析与比较。</summary>
public readonly struct VersionTriple : IComparable<VersionTriple>
{
    public readonly int Major;
    public readonly int Minor;
    public readonly int Patch;

    public VersionTriple(int major, int minor, int patch)
    {
        Major = major;
        Minor = minor;
        Patch = patch;
    }

    public static bool TryParse(string? text, out VersionTriple value)
    {
        value = default;
        // net48 引用程序集无可空性标注，IsNullOrWhiteSpace 的流收窄不可靠，必须显式判 null
        if (text == null || string.IsNullOrWhiteSpace(text)) return false;

        // 容忍 "1.0.1-win10" 这类带后缀的写法：取 '-' 前的数字主体
        var core = text.Trim().Split('-')[0];
        var parts = core.Split('.');
        if (parts.Length < 1 || parts.Length > 3) return false;

        int major = 0, minor = 0, patch = 0;
        if (!int.TryParse(parts[0], out major)) return false;
        if (parts.Length >= 2 && !int.TryParse(parts[1], out minor)) return false;
        if (parts.Length >= 3 && !int.TryParse(parts[2], out patch)) return false;

        value = new VersionTriple(major, minor, patch);
        return true;
    }

    public int CompareTo(VersionTriple other)
    {
        if (Major != other.Major) return Major < other.Major ? -1 : 1;
        if (Minor != other.Minor) return Minor < other.Minor ? -1 : 1;
        if (Patch != other.Patch) return Patch < other.Patch ? -1 : 1;
        return 0;
    }

    public override string ToString() => $"{Major}.{Minor}.{Patch}";
}

/// <summary>版本获取与更新级别判定。</summary>
public static class VersionHelper
{
    /// <summary>
    /// 本地版本号。VM 位于 Scroff.Core，版本定义在壳 exe 的 InformationalVersion 上
    /// （如 "1.0.1-win7"），因此读入口程序集。
    /// </summary>
    public static string GetLocalVersionText()
    {
        try
        {
            var asm = Assembly.GetEntryAssembly() ?? Assembly.GetExecutingAssembly();
            var v = asm.GetCustomAttribute<AssemblyInformationalVersionAttribute>();
            return v != null && !string.IsNullOrEmpty(v.InformationalVersion)
                ? v.InformationalVersion
                : "未知版本";
        }
        catch
        {
            return "未知版本";
        }
    }

    public static VersionTriple GetLocalVersion()
    {
        if (TryParseNumeric(GetLocalVersionText(), out var triple)) return triple;
        return default;
    }

    private static bool TryParseNumeric(string text, out VersionTriple value)
        => VersionTriple.TryParse(text, out value);

    /// <summary>
    /// 更新级别判定（远端版本必须严格新于本地，绝不降级）：
    ///   远端 &lt;= 本地          → 无需更新
    ///   远端大版本号 != 本地    → 强制更新（用户无跳过权限）
    ///   仅小版本/特性版本差异  → 可选更新（允许跳过）
    /// </summary>
    public static UpdateKind Determine(VersionTriple local, VersionTriple remote)
    {
        if (remote.CompareTo(local) <= 0) return UpdateKind.UpToDate;
        if (remote.Major != local.Major) return UpdateKind.Forced;
        return UpdateKind.Optional;
    }
}
