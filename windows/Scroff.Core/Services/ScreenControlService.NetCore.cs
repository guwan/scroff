#if !NETFRAMEWORK
// ============================================================================
// 现代版（Win10/11 / net8）屏幕控制实现
// 实测策略：单次 HWND_BROADCAST SendMessage 即可送达顶层窗口；
// 唤醒顺序 = 先发消息更新系统状态，再模拟 1px 鼠标微移 + Shift 键。
// Win7 的广播不可靠，另有 EnumWindows 兜底实现，见 ScreenControlService.NetFx.cs。
// ============================================================================
using System.Runtime.InteropServices;

namespace Scroff.Services;

public partial class ScreenControlService
{
    [DllImport("user32.dll")]
    private static extern int SendMessage(int hWnd, int hMsg, int wParam, int lParam);

    private const int HWND_BROADCAST = 0xFFFF;
    private const int WM_SYSCOMMAND = 0x0112;
    private const int SC_MONITORPOWER = 0xF170;
    private const int MONITOR_OFF = 2;
    private const int MONITOR_ON = -1;

    [DllImport("user32.dll")]
    private static extern void mouse_event(int dwFlags, int dx, int dy, int dwData, int dwExtraInfo);

    private const int MOUSEEVENTF_MOVE = 0x0001;

    [DllImport("user32.dll")]
    private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, int dwExtraInfo);

    private const byte VK_SHIFT = 0x10;
    private const uint KEYEVENTF_KEYUP = 0x0002;

    public ExecutionResult TurnScreenOff()
    {
        try
        {
            int result = SendMessage(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, MONITOR_OFF);
            return new ExecutionResult
            {
                Action = ScheduleAction.ScreenOff,
                Success = result != 0,
                Message = result != 0 ? "已发送关闭指令" : "广播消息无窗口响应"
            };
        }
        catch (System.Exception ex)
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
            // 1. 发送系统消息（更新 Windows 内部显示器状态）
            int result = SendMessage(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, MONITOR_ON);

            // 2. 模拟鼠标微移（1 像素，触发显示器唤醒）
            mouse_event(MOUSEEVENTF_MOVE, 1, 1, 0, 0);
            System.Threading.Thread.Sleep(20);
            mouse_event(MOUSEEVENTF_MOVE, -1, -1, 0, 0);

            // 3. 模拟 Shift 键按下与释放（进一步确保唤醒）
            keybd_event(VK_SHIFT, 0, 0, 0);
            System.Threading.Thread.Sleep(20);
            keybd_event(VK_SHIFT, 0, KEYEVENTF_KEYUP, 0);

            return new ExecutionResult
            {
                Action = ScheduleAction.ScreenOn,
                Success = result != 0,
                Message = result != 0
                    ? "已发送开启指令并模拟输入事件"
                    : "广播消息无窗口响应（已模拟输入事件作为兜底）"
            };
        }
        catch (System.Exception ex)
        {
            return new ExecutionResult
            {
                Action = ScheduleAction.ScreenOn,
                Success = false,
                Message = ex.GetType().Name + ": " + ex.Message
            };
        }
    }
}
#endif
