package com.scroff.server.remote;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * scrcpy v2.7 server 协议常量与控制消息二进制编码。
 *
 * <p>协议依据（scrcpy v2.7 源码）：
 * <ul>
 *   <li>控制消息：control/ControlMessageReader.java 的解析格式，客户端只负责按同一格式写出</li>
 *   <li>视频流：device/Streamer.java — 12 字节 video header（codecId+w+h），
 *       每个包 12 字节 frame meta（ptsAndFlags 8B + packetSize 4B）+ 载荷</li>
 *   <li>连接握手：device/DesktopConnection.java — forward 模式下设备端
 *       LocalServerSocket 依次 accept video/control，第一个 socket 先发 1 字节 dummy</li>
 * </ul>
 */
public final class ScrcpyProtocol {

    /** 与 resources/scrcpy/ 下的 jar 版本严格一致（server 会校验第一个参数） */
    public static final String SERVER_VERSION = "2.7";

    /** 设备端 jar 存放路径（/data/local/tmp 为 adb push 的常规可写目录） */
    public static final String DEVICE_JAR_PATH = "/data/local/tmp/scroff-scrcpy.jar";

    /** scrcpy server 在设备端 abstract socket 的命名前缀（DesktopConnection 固定用它） */
    public static final String SOCKET_NAME_PREFIX = "scrcpy";

    // ---- ControlMessage type（control/ControlMessage.java） ----
    public static final int TYPE_INJECT_KEYCODE = 0;
    public static final int TYPE_INJECT_TEXT = 1;
    public static final int TYPE_INJECT_TOUCH_EVENT = 2;
    public static final int TYPE_INJECT_SCROLL_EVENT = 3;
    public static final int TYPE_BACK_OR_SCREEN_ON = 4;
    public static final int TYPE_SET_SCREEN_POWER_MODE = 10;
    public static final int TYPE_ROTATE_DEVICE = 11;

    // ---- KeyEvent action ----
    public static final int KEY_ACTION_DOWN = 0;
    public static final int KEY_ACTION_UP = 1;

    // ---- MotionEvent action / buttons ----
    public static final int MOTION_ACTION_DOWN = 0;
    public static final int MOTION_ACTION_UP = 1;
    public static final int MOTION_ACTION_MOVE = 2;
    public static final int BUTTON_PRIMARY = 1;

    // ---- 常用 KEYCODE ----
    public static final int KEYCODE_HOME = 3;
    public static final int KEYCODE_BACK = 4;
    public static final int KEYCODE_VOLUME_UP = 24;
    public static final int KEYCODE_VOLUME_DOWN = 25;
    public static final int KEYCODE_POWER = 26;
    public static final int KEYCODE_ENTER = 66;
    public static final int KEYCODE_MENU = 82;
    public static final int KEYCODE_APP_SWITCH = 187;

    // ---- SurfaceControl 电源模式（Device.SCREEN_POWER_MODE_*） ----
    public static final int POWER_MODE_OFF = 0;
    public static final int POWER_MODE_NORMAL = 2;

    /** scrcpy 视频包 flag 位（Streamer.PACKET_FLAG_*） */
    public static final long PACKET_FLAG_CONFIG = 1L << 63;
    public static final long PACKET_FLAG_KEY_FRAME = 1L << 62;

    /** TYPE_INJECT_TEXT 的 UTF-8 长度上限（ControlMessageReader.INJECT_TEXT_MAX_LENGTH） */
    public static final int INJECT_TEXT_MAX_BYTES = 300;

    private ScrcpyProtocol() {
    }

    /**
     * 计算设备端 abstract socket 名。scid 必须与启动参数 scid= 的十六进制一致。
     * getSocketName: "scrcpy" + String.format("_%08x", scid)
     */
    public static String abstractSocketName(int scid) {
        return SOCKET_NAME_PREFIX + String.format("_%08x", scid);
    }

    /** 注入 keycode（KEYCODE_*）：type + action(1) + keycode(4) + repeat(4) + metaState(4) */
    public static byte[] injectKeycode(int action, int keycode) {
        ByteBuffer b = ByteBuffer.allocate(14);
        b.put((byte) TYPE_INJECT_KEYCODE);
        b.put((byte) action);
        b.putInt(keycode);
        b.putInt(0); // repeat
        b.putInt(0); // metaState
        return b.array();
    }

    /** 注入文本（UTF-8 ≤ 300 字节）：type + len(4) + utf8 */
    public static byte[] injectText(String text) {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > INJECT_TEXT_MAX_BYTES) {
            throw new IllegalArgumentException("注入文本过长: " + utf8.length + " > " + INJECT_TEXT_MAX_BYTES);
        }
        ByteBuffer b = ByteBuffer.allocate(5 + utf8.length);
        b.put((byte) TYPE_INJECT_TEXT);
        b.putInt(utf8.length);
        b.put(utf8);
        return b.array();
    }

    /**
     * 注入触摸/鼠标事件。
     *
     * @param action   MOTION_ACTION_DOWN/UP/MOVE
     * @param x/y      视频坐标（0..w, 0..h）
     * @param w/h      当前视频尺寸（服务端用它把视频坐标换算成物理屏幕坐标）
     * @param pressure 0..1，DOWN/MOVE 为 1.0，UP 为 0
     */
    public static byte[] injectTouch(int action, int x, int y, int w, int h, float pressure) {
        // type(1) + action(1) + pointerId(8) + x(4) + y(4) + w(2) + h(2) + pressure(2) + actionButton(4) + buttons(4)
        ByteBuffer b = ByteBuffer.allocate(32);
        b.put((byte) TYPE_INJECT_TOUCH_EVENT);
        b.put((byte) action);
        b.putLong(-1); // pointerId=-1：模拟鼠标（与 scrcpy client 的 POINTER_ID_MOUSE 一致）
        b.putInt(x);
        b.putInt(y);
        b.putShort((short) w);
        b.putShort((short) h);
        b.putShort(u16FixedPoint(pressure));
        b.putInt(BUTTON_PRIMARY); // actionButton
        b.putInt(BUTTON_PRIMARY); // buttons
        return b.array();
    }

    /**
     * 注入滚轮事件：type + x(4) + y(4) + w(2) + h(2) + hScroll(2) + vScroll(2) + buttons(4)
     *
     * @param vScroll -1（向下滚）.. 1（向上滚）
     */
    public static byte[] injectScroll(int x, int y, int w, int h, float vScroll) {
        ByteBuffer b = ByteBuffer.allocate(21);
        b.put((byte) TYPE_INJECT_SCROLL_EVENT);
        b.putInt(x);
        b.putInt(y);
        b.putShort((short) w);
        b.putShort((short) h);
        b.putShort(i16FixedPoint(0));
        b.putShort(i16FixedPoint(vScroll));
        b.putInt(0); // buttons
        return b.array();
    }

    /** BACK_OR_SCREEN_ON：屏幕关闭时唤醒，否则等效返回键。action: 0=down 1=up */
    public static byte[] backOrScreenOn(int action) {
        ByteBuffer b = ByteBuffer.allocate(2);
        b.put((byte) TYPE_BACK_OR_SCREEN_ON);
        b.put((byte) action);
        return b.array();
    }

    /** 直接设置屏幕电源模式（0=OFF 关屏 / 2=NORMAL 开屏），不走输入注入 */
    public static byte[] setScreenPowerMode(int mode) {
        ByteBuffer b = ByteBuffer.allocate(2);
        b.put((byte) TYPE_SET_SCREEN_POWER_MODE);
        b.put((byte) mode);
        return b.array();
    }

    /** 旋转设备屏幕（TYPE_ROTATE_DEVICE，空消息体） */
    public static byte[] rotateDevice() {
        return new byte[]{(byte) TYPE_ROTATE_DEVICE};
    }

    /** 解析 frame meta 的 8 字节 ptsAndFlags：是否 config 包 */
    public static boolean isConfigPacket(long ptsAndFlags) {
        return (ptsAndFlags & PACKET_FLAG_CONFIG) != 0;
    }

    /** 解析 frame meta 的 8 字节 ptsAndFlags：是否关键帧 */
    public static boolean isKeyFrame(long ptsAndFlags) {
        return (ptsAndFlags & PACKET_FLAG_KEY_FRAME) != 0;
    }

    /** 从 ptsAndFlags 提取 pts（微秒） */
    public static long extractPts(long ptsAndFlags) {
        return ptsAndFlags & ~(PACKET_FLAG_CONFIG | PACKET_FLAG_KEY_FRAME);
    }

    /** 0..1 → u16 fixed point（Binary.u16FixedPointToFloat 的逆变换） */
    private static short u16FixedPoint(float f) {
        if (f <= 0) return 0;
        int i = Math.round(f * 65535f);
        return (short) Math.min(i, 0xFFFF);
    }

    /** -1..1 → i16 fixed point（Binary.i16FixedPointToFloat 的逆变换） */
    private static short i16FixedPoint(float f) {
        return (short) Math.round(Math.max(-1f, Math.min(1f, f)) * 32767f);
    }

    /**
     * 从 H.264 Annex B config 包（CSD = SPS + PPS）解析出 WebCodecs 的 codec 字符串。
     * 即在 SPS NALU（type=7）里取 profile/constraint/level 三个字节拼成 "avc1.xxyyzz"。
     * 解析失败返回 null（前端回退到默认 codec 字符串）。
     */
    public static String parseAvcCodecString(byte[] csd) {
        for (int i = 0; i + 3 < csd.length; i++) {
            if (csd[i] == 0 && csd[i + 1] == 0) {
                int nalStart = -1;
                if (csd[i + 2] == 1) {
                    nalStart = i + 3;
                } else if (i + 3 < csd.length && csd[i + 2] == 0 && csd[i + 3] == 1) {
                    nalStart = i + 4;
                }
                if (nalStart >= 0 && nalStart < csd.length && (csd[nalStart] & 0x1F) == 7
                        && nalStart + 3 < csd.length) {
                    return "avc1." + hex(csd[nalStart + 1]) + hex(csd[nalStart + 2]) + hex(csd[nalStart + 3]);
                }
            }
        }
        return null;
    }

    private static String hex(int b) {
        return String.format("%02x", b & 0xFF);
    }

    /** 供调试/日志用：把一包 H.264 CSD 的前几个字节拼成可读 hex */
    public static String hexPrefix(byte[] data, int max) {
        ByteArrayOutputStream sb = new ByteArrayOutputStream();
        int n = Math.min(max, data.length);
        for (int i = 0; i < n; i++) {
            sb.writeBytes(String.format("%02x ", data[i]).getBytes(StandardCharsets.US_ASCII));
        }
        return new String(sb.toByteArray(), StandardCharsets.US_ASCII);
    }
}
