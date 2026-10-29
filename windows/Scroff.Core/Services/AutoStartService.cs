using System;
using Microsoft.Win32;

namespace Scroff.Services;

/// <summary>
/// 开机自启服务 - 通过注册表 HKCU\...\Run 管理开机启动。
/// </summary>
public static class AutoStartService
{
    private const string AppName = "Scroff";

    // Environment.ProcessPath 仅 net5+ 提供，net48 用 Process.MainModule 取路径。
    private static readonly string ExecutablePath = ResolveExecutablePath();

    private static string ResolveExecutablePath()
    {
#if NETFRAMEWORK
        try
        {
            return System.Diagnostics.Process.GetCurrentProcess().MainModule?.FileName ?? "";
        }
        catch
        {
            return "";
        }
#else
        return Environment.ProcessPath ?? "";
#endif
    }

    private static RegistryKey? GetRunKey(bool writable)
    {
        return Registry.CurrentUser.OpenSubKey(
            @"Software\Microsoft\Windows\CurrentVersion\Run", writable);
    }

    /// <summary>是否已启用开机自启</summary>
    public static bool IsEnabled()
    {
        try
        {
            using var key = GetRunKey(false);
            var value = key?.GetValue(AppName) as string;
            return value != null && value.Equals(ExecutablePath, StringComparison.OrdinalIgnoreCase);
        }
        catch
        {
            return false;
        }
    }

    /// <summary>启用开机自启</summary>
    public static void Enable()
    {
        using var key = GetRunKey(true);
        key?.SetValue(AppName, ExecutablePath);
    }

    /// <summary>禁用开机自启</summary>
    public static void Disable()
    {
        using var key = GetRunKey(true);
        key?.DeleteValue(AppName, false);
    }
}
