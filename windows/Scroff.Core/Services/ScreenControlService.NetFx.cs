#if NETFRAMEWORK
// ============================================================================
// Win7 兼容（.NET Framework 4.8）屏幕控制实现
// 实测：Win7 上 HWND_BROADCAST + SC_MONITORPOWER 不可靠（很多顶层窗口不响应广播），
// 必须 PostMessage 异步广播 + EnumWindows 枚举所有可见顶层窗口逐个同步兜底。
// 唤醒顺序与现代版相反：先模拟较大动作输入（3px 鼠标 + Scroll Lock）触发 DDC/CI，
// 再发 MONITOR_ON 让 GPU 从省电态恢复。
// 这些行为来自真机实测，重构时只做工程归并，不得改动时序。
// ============================================================================
using System;
using System.Runtime.InteropServices;

namespace Scroff.Services;

public partial class ScreenControlService
{
    [DllImport("user32.dll", CharSet = CharSet.Auto)]
    private static extern IntPtr SendMessage(IntPtr hWnd, uint Msg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll", CharSet = CharSet.Auto)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool PostMessage(IntPtr hWnd, uint Msg, IntPtr wParam, IntPtr lParam);

    private static readonly IntPtr HWND_BROADCAST = new IntPtr(0xFFFF);
    private const uint WM_SYSCOMMAND = 0x0112;
    private static readonly IntPtr SC_MONITORPOWER = new IntPtr(0xF170);
    private static readonly IntPtr MONITOR_OFF = new IntPtr(2);
    private static readonly IntPtr MONITOR_ON = new IntPtr(-1);

    private delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool IsWindowVisible(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern void mouse_event(int dwFlags, int dx, int dy, int dwData, int dwExtraInfo);

    private const int MOUSEEVENTF_MOVE = 0x0001;

    [DllImport("user32.dll")]
    private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, int dwExtraInfo);

    private const byte VK_SCROLL = 0x91;
    private const uint KEYEVENTF_KEYUP = 0x0002;

    public ExecutionResult TurnScreenOff()
    {
        try
        {
            PostMessage(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, MONITOR_OFF);
            BroadcastMonitorPower(MONITOR_OFF);
            return new ExecutionResult
            {
                Action = ScheduleAction.ScreenOff,
                Success = true,
                Message = "已发送关闭指令（PostMessage 广播 + 枚举兜底）"
            };
        }
        catch (Exception ex)
        {
            return new ExecutionResult
            {
                Action = ScheduleAction.ScreenOff,
                Success = false,
                Message = ex.GetType().Name + ": " + ex.Message
            };
        }
    }

    public ExecutionResult TurnScreenOn()
    {
        try
        {
            // 1) 先模拟输入（关键）：较大动作的鼠标移动 + SCROLL LOCK 按键
            //    SCROLL LOCK 是远程唤醒工具的标准键（TeamViewer 等），无副作用
            mouse_event(MOUSEEVENTF_MOVE, 3, 3, 0, 0);
            System.Threading.Thread.Sleep(30);
            mouse_event(MOUSEEVENTF_MOVE, -3, -3, 0, 0);

            keybd_event(VK_SCROLL, 0, 0, 0);
            System.Threading.Thread.Sleep(30);
            keybd_event(VK_SCROLL, 0, KEYEVENTF_KEYUP, 0);

            // 2) 再发 MONITOR_ON 消息兜底：让 GPU 状态从省电恢复
            PostMessage(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, MONITOR_ON);
            BroadcastMonitorPower(MONITOR_ON);

            return new ExecutionResult
            {
                Action = ScheduleAction.ScreenOn,
                Success = true,
                Message = "已发送开启指令（模拟输入 + 广播 + 枚举兜底）"
            };
        }
        catch (Exception ex)
        {
            return new ExecutionResult
            {
                Action = ScheduleAction.ScreenOn,
                Success = false,
                Message = ex.GetType().Name + ": " + ex.Message
            };
        }
    }

    /// <summary>枚举所有可见顶层窗口，对每个发送 SC_MONITORPOWER，解决 Win7 广播不到顶层窗口的问题。</summary>
    private static void BroadcastMonitorPower(IntPtr monitorState)
    {
        EnumWindows((hWnd, lParam) =>
        {
            if (IsWindowVisible(hWnd))
                SendMessage(hWnd, WM_SYSCOMMAND, SC_MONITORPOWER, monitorState);
            return true;
        }, IntPtr.Zero);
    }
}
#endif
