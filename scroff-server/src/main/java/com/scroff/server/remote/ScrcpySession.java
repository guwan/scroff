package com.scroff.server.remote;

import com.scroff.server.service.AdbService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一台设备的 scrcpy 远程控制会话。
 *
 * <p>生命周期：
 * <pre>
 * start():
 *   adb push scrcpy-server.jar → /data/local/tmp
 *   adb forward tcp:{port} → localabstract:scrcpy_{scid}
 *   启动常驻进程 app_process ... Server 2.7 (tunnel_forward=true, audio=false)
 *   连接 video socket（读 dummy byte + 64B 设备名 + 12B video header）
 *   连接 control socket
 *   视频泵线程：解 frame meta → 转发 [tag][pts][payload] 到浏览器 WebSocket
 * handleClientMessage(): 浏览器 JSON 指令 → scrcpy 控制消息 → control socket
 * stop(): 杀进程、关 socket、移除 forward
 * </pre>
 *
 * <p>线程模型：
 * <ul>
 *   <li>videoPump：阻塞读视频 socket，二进制转发到 WS（唯一的生产者）</li>
 *   <li>stderrPump：收集 adb shell 进程 stderr 尾部若干行，用于失败诊断</li>
 *   <li>controlDrain：丢弃设备→客户端方向的控制消息（剪贴板事件等），防止对端写阻塞</li>
 *   <li>WS 容器线程：handleClientMessage 写 control socket（synchronized）</li>
 *   <li>所有向 WS 写操作都以 {@code synchronized (ws)} 保护</li>
 * </ul>
 */
@Slf4j
public class ScrcpySession {

    /** 发给浏览器的二进制消息 tag（1B tag + 8B pts + payload） */
    public static final byte TAG_CONFIG = 1;
    public static final byte TAG_KEY_FRAME = 2;
    public static final byte TAG_DELTA_FRAME = 3;

    private static final int CONNECT_RETRY_MS = 300;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int INITIAL_READ_TIMEOUT_MS = 15_000;

    private final long deviceId;
    private final String deviceName;
    private final String address;
    private final AdbService adbService;
    private final com.scroff.server.config.ScroffProperties props;
    private final File serverJar;
    private final int scid;
    private final String abstractName;
    private final int localPort;

    private final WebSocketSession ws;
    private final AtomicLong frameCount = new AtomicLong();

    private Process adbProc;
    private Socket videoSocket;
    private Socket controlSocket;
    private DataInputStream videoIn;
    private OutputStream controlOut;

    private volatile int videoWidth;
    private volatile int videoHeight;
    private volatile boolean started;
    private volatile boolean closed;
    private volatile String stopReason;

    private Thread videoPump;
    private Thread stderrPump;
    private Thread controlDrain;
    private final StringBuilder stderrTail = new StringBuilder();

    public ScrcpySession(long deviceId, String deviceName, String address,
                         AdbService adbService, File serverJar,
                         int scid, int localPort, WebSocketSession ws,
                         com.scroff.server.config.ScroffProperties props) {
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        this.address = address;
        this.adbService = adbService;
        this.serverJar = serverJar;
        this.scid = scid;
        this.localPort = localPort;
        this.abstractName = ScrcpyProtocol.abstractSocketName(scid);
        this.ws = ws;
        this.props = props;
    }

    public long getDeviceId() {
        return deviceId;
    }

    /** 会话绑定的浏览器 WS（用于所有权判断，避免误杀其他标签页的会话） */
    public WebSocketSession getWs() {
        return ws;
    }

    public boolean isStarted() {
        return started;
    }

    public int getVideoWidth() {
        return videoWidth;
    }

    public int getVideoHeight() {
        return videoHeight;
    }

    public long getFrameCount() {
        return frameCount.get();
    }

    // ------------------------------------------------------------------
    // 启动
    // ------------------------------------------------------------------

    /**
     * 建立会话全链路。任何一步失败都抛异常（由 Service 统一收尾）。
     * 所有异常统一包装成带上下文的消息（异常类名 + 设备端 stderr 尾部），
     * 避免 e.getMessage() 为 null 时浏览器端只能看到 "建链失败: null"。
     */
    public void start() throws IOException, InterruptedException {
        try {
            doStart();
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
            throw new IOException("scrcpy 建链失败: " + msg + stderrTailSummary(), e);
        }
    }

    private void doStart() throws IOException, InterruptedException {
        if (closed) {
            throw new IOException("会话已被取消");
        }
        // 1) 确保设备已连接（幂等）
        adbService.connect(address.split(":")[0], Integer.parseInt(address.split(":")[1]));
        if (closed) {
            throw new IOException("会话已被取消");
        }

        // 2) 推送 server jar（70KB，秒级）
        var push = adbService.exec("-s", address, "push", serverJar.getAbsolutePath(), ScrcpyProtocol.DEVICE_JAR_PATH);
        if (!push.isSuccess()) {
            throw new IOException("推送 scrcpy-server 失败: " + push.getErrorMessage());
        }

        // 3) adb forward：本机 tcp:localPort → 设备 localabstract:{abstractName}
        var fwd = adbService.exec("-s", address, "forward", "tcp:" + localPort, "localabstract:" + abstractName);
        if (!fwd.isSuccess()) {
            throw new IOException("adb forward 失败: " + fwd.getErrorMessage());
        }

        // 4) 启动常驻 server 进程（audio 关闭：只用 video + control 两个 socket）
        //    注意：v2.x 没有 log_to_console 参数（v1.x 才有），传了只会打 WARN
        String shellCmd = "CLASSPATH=" + ScrcpyProtocol.DEVICE_JAR_PATH
                + " app_process / com.genymobile.scrcpy.Server " + ScrcpyProtocol.SERVER_VERSION
                + " log_level=info"
                + " scid=" + String.format("%08x", scid)
                + " tunnel_forward=true"
                + " video=true audio=false control=true"
                + " max_size=" + props.getRemote().getMaxSize()
                + " max_fps=" + props.getRemote().getMaxFps()
                + " video_bit_rate=" + props.getRemote().getBitRate()
                + " video_codec=h264"
                + " cleanup=true";
        adbProc = adbService.startDetached("-s", address, "shell", shellCmd);
        startStderrPump();

        // 5-7) 连接 video + control 两个 socket 并完成握手（带重试，见 handshakeWithRetry）
        //      此时服务端 DesktopConnection.open 已返回，读到的数据有效
        handshakeWithRetry();

        // 8) 启动视频泵，恢复正常读超时（读到 EOF 说明 server 退出）；开启控制方向排空线程
        videoSocket.setSoTimeout(0);
        started = true;
        startVideoPump();
        startControlDrain();

        // 9) 通知浏览器已就绪
        sendJson("started", "name", deviceName, "width", videoWidth, "height", videoHeight);
        log.info("远程控制会话已建立: {} ({}) tcp:{}", deviceName, address, localPort);
    }

    /**
     * 连接两个 socket 并完成握手，带整体重试。
     *
     * <p>关键坑（真机实测确认）：adb forward 的 TCP 监听器会**立即接受**连接，
     * 不等设备端 LocalServerSocket 就绪——app_process 启动需要约 1 秒，
     * 过早连接时 adbd 转发失败会直接断开，表现为读第一个字节就 EOF。
     * 因此「连接后 EOF / 读超时」必须当作连接失败重试（连 EOF 也要重连整套 socket）。
     *
     * <p>握手顺序（v2.7 协议）：先连 video、再连 control（两个都建好后服务端才发数据），
     * 然后读 dummy byte(1B) → 设备名(64B) → video header(12B)。
     */
    private void handshakeWithRetry() throws IOException {
        long deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;
        IOException last = null;
        int attempts = 0;
        while (System.currentTimeMillis() < deadline) {
            if (adbProc != null && !adbProc.isAlive()) {
                throw new IOException("scrcpy server 进程已退出: " + stderrTailSummary()
                        + " | 设备端日志: " + deviceLogcatTail());
            }
            attempts++;
            try {
                openAndHandshake();
                log.info("scrcpy 握手成功: {} (第 {} 次尝试)", deviceName, attempts);
                return;
            } catch (IOException e) {
                last = e;
                closeQuietly(videoSocket);
                videoSocket = null;
                videoIn = null;
                closeQuietly(controlSocket);
                controlSocket = null;
                controlOut = null;
                try {
                    Thread.sleep(CONNECT_RETRY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("连接被中断", ie);
                }
            }
        }
        throw new IOException("握手超时（" + CONNECT_TIMEOUT_MS + "ms/" + attempts + " 次尝试）: "
                + (last != null ? last.getMessage() : "") + " | 设备端日志: " + deviceLogcatTail());
    }

    /** 单次尝试：连接两个 socket + 读完整握手数据。任何失败抛 IOException 由上层重试。 */
    private void openAndHandshake() throws IOException {
        // video socket（设备端 accept 的第一个连接）
        videoSocket = new Socket();
        videoSocket.connect(new InetSocketAddress("127.0.0.1", localPort), 1500);
        videoSocket.setTcpNoDelay(true);
        videoSocket.setSoTimeout(INITIAL_READ_TIMEOUT_MS);
        videoIn = new DataInputStream(videoSocket.getInputStream());

        // control socket（必须在读设备名/video header 之前！v2.7 先 accept 两个 socket 再发数据）
        controlSocket = new Socket();
        controlSocket.connect(new InetSocketAddress("127.0.0.1", localPort), 1500);
        controlSocket.setTcpNoDelay(true);
        controlOut = controlSocket.getOutputStream();

        // dummy byte（send_dummy_byte 默认 true：设备端 accept video 后先发 1 字节）
        int dummy = videoIn.readUnsignedByte();
        if (dummy != 0) {
            throw new IOException("video socket 握手异常：第一个字节=" + dummy);
        }

        // 64 字节设备名（send_device_meta 默认 true）
        byte[] deviceMeta = new byte[64];
        videoIn.readFully(deviceMeta);
        String metaName = new String(deviceMeta, StandardCharsets.UTF_8).trim();
        log.info("scrcpy 会话设备名: [{}] ({})", metaName, deviceName);

        // 12 字节 video header：codecId(4) + width(4) + height(4)
        // 注意部分盒子（如 A133）上报占位尺寸（64x0），真实分辨率以 SPS 为准，仅供展示
        byte[] header = new byte[12];
        videoIn.readFully(header);
        ByteBuffer hb = ByteBuffer.wrap(header);
        int codecId = hb.getInt();
        videoWidth = hb.getInt();
        videoHeight = hb.getInt();
        log.info("scrcpy 视频流: codecId={} size={}x{}", codecId, videoWidth, videoHeight);
    }

    /** 失败诊断：抓设备端 scrcpy 日志尾部（tag=scrcpy），帮助定位 server 崩溃原因 */
    private String deviceLogcatTail() {
        try {
            var r = adbService.execShell(address, "logcat -d -s scrcpy -t 30");
            if (r.isSuccess() && !r.getStdout().isEmpty()) {
                return r.getStdout().replace('\n', ' ').trim();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    // ------------------------------------------------------------------
    // 泵线程
    // ------------------------------------------------------------------

    private void startVideoPump() {
        videoPump = new Thread(this::videoPumpLoop, "scrcpy-video-" + deviceId);
        videoPump.setDaemon(true);
        videoPump.start();
    }

    private void videoPumpLoop() {
        try {
            byte[] meta = new byte[12];
            ByteBuffer mb = ByteBuffer.wrap(meta);
            while (!closed) {
                videoIn.readFully(meta);
                mb.rewind();
                long ptsAndFlags = mb.getLong();
                int size = mb.getInt();
                if (size < 0 || size > 8 * 1024 * 1024) {
                    throw new IOException("非法视频包大小: " + size);
                }
                byte[] payload = new byte[size];
                videoIn.readFully(payload);

                byte tag = ScrcpyProtocol.isConfigPacket(ptsAndFlags) ? TAG_CONFIG
                        : ScrcpyProtocol.isKeyFrame(ptsAndFlags) ? TAG_KEY_FRAME : TAG_DELTA_FRAME;
                long pts = ScrcpyProtocol.extractPts(ptsAndFlags);

                ByteBuffer out = ByteBuffer.allocate(9 + payload.length);
                out.put(tag);
                out.putLong(pts);
                out.put(payload);

                frameCount.incrementAndGet();
                synchronized (ws) {
                    if (!closed && ws.isOpen()) {
                        ws.sendMessage(new BinaryMessage(out.array()));
                    }
                }
            }
        } catch (Exception e) {
            if (!closed) {
                String reason = "视频流中断: " + e.getMessage() + stderrTailSummary();
                log.warn("远程控制会话视频泵退出: {} ({}): {}", deviceName, address, reason);
                stop(reason);
            }
        }
    }

    private void startStderrPump() {
        stderrPump = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(adbProc.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (stderrTail) {
                        stderrTail.append(line).append('\n');
                        // 只保留最后 10 行
                        int idx = 0;
                        for (int i = 0; i < 10; i++) {
                            int nl = stderrTail.indexOf("\n", idx);
                            if (nl < 0) break;
                            idx = nl + 1;
                        }
                        if (idx > 0) {
                            stderrTail.delete(0, idx);
                        }
                    }
                }
            } catch (IOException ignored) {
                // 进程结束时流关闭属正常
            }
        }, "scrcpy-stderr-" + deviceId);
        stderrPump.setDaemon(true);
        stderrPump.start();
    }

    private void startControlDrain() {
        controlDrain = new Thread(() -> {
            // 不用 try-with-resources：线程意外退出时不能把 controlSocket 一起关掉，
            // 否则后续控制指令写失败（socket 生命周期由 stop() 统一管理）
            try {
                InputStream in = controlSocket.getInputStream();
                byte[] buf = new byte[4096];
                while (in.read(buf) >= 0) {
                    // 丢弃设备→客户端方向的消息（剪贴板事件等）
                }
                log.warn("scrcpy 控制流被设备端关闭: {} ({})", deviceName, address);
            } catch (java.nio.channels.ClosedByInterruptException | java.net.SocketException ignored) {
                // 会话结束时正常
            } catch (IOException e) {
                log.debug("scrcpy 控制流读取异常（会话可能已关闭）: {}: {}", deviceName, e.getMessage());
            }
        }, "scrcpy-drain-" + deviceId);
        controlDrain.setDaemon(true);
        controlDrain.start();
    }

    private String stderrTailSummary() {
        synchronized (stderrTail) {
            String s = stderrTail.toString().trim();
            return s.isEmpty() ? "" : " | server输出: " + s.replace('\n', ' ');
        }
    }

    // ------------------------------------------------------------------
    // 浏览器指令 → scrcpy 控制消息
    // ------------------------------------------------------------------

    /**
     * 处理浏览器 JSON 指令。格式见 templates/remote.html。
     *
     * <pre>
     * {t:"touch",   a:0|1|2, x, y, w, h}          触摸（MotionEvent action）
     * {t:"scroll",  x, y, w, h, dy}                滚轮（dy: +1 上 / -1 下）
     * {t:"keycode", code: KEYCODE}                  按下+抬起一对
     * {t:"text",    text}                           注入文本
     * {t:"power",   on:true|false}                 直接开关屏幕电源
     * {t:"wake"}                                    唤醒（BACK_OR_SCREEN_ON）
     * {t:"rotate"}                                  旋转
     * </pre>
     */
    public void handleClientMessage(com.fasterxml.jackson.databind.JsonNode msg) {
        if (!started || closed) {
            return;
        }
        try {
            String type = msg.path("t").asText("");
            byte[] payload = encodeControlMessage(type, msg);
            if (payload == null) {
                sendJson("info", "msg", "未知指令类型: " + type);
                return;
            }
            synchronized (controlOut) {
                controlOut.write(payload);
                controlOut.flush();
            }
        } catch (Exception e) {
            String detail = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
            log.warn("处理远程控制指令失败: {} ({})", deviceName, detail, e);
            stop("控制指令失败: " + detail
                    + (e instanceof java.io.IOException ? " | 设备端日志: " + deviceLogcatTail() : ""));
        }
    }

    private byte[] encodeControlMessage(String type, com.fasterxml.jackson.databind.JsonNode msg) {
        switch (type) {
            case "touch": {
                int action = msg.path("a").asInt(-1);
                int x = msg.path("x").asInt();
                int y = msg.path("y").asInt();
                int w = msg.path("w").asInt();
                int h = msg.path("h").asInt();
                if (action < 0 || w <= 0 || h <= 0) {
                    return null;
                }
                if (x < 0) x = 0;
                if (y < 0) y = 0;
                float pressure = action == ScrcpyProtocol.MOTION_ACTION_UP ? 0f : 1.0f;
                return ScrcpyProtocol.injectTouch(action, x, y, w, h, pressure);
            }
            case "scroll": {
                int x = Math.max(0, msg.path("x").asInt());
                int y = Math.max(0, msg.path("y").asInt());
                int w = msg.path("w").asInt();
                int h = msg.path("h").asInt();
                int dy = msg.path("dy").asInt(-1);
                if (w <= 0 || h <= 0) {
                    return null;
                }
                // 浏览器 wheel.deltaY > 0 是向下滚 → vScroll 取 -1
                return ScrcpyProtocol.injectScroll(x, y, w, h, dy > 0 ? -1f : 1f);
            }
            case "keycode": {
                int code = msg.path("code").asInt();
                if (code <= 0) {
                    return null;
                }
                // down + up 一对，服务端按流顺序依次解析执行
                byte[] down = ScrcpyProtocol.injectKeycode(ScrcpyProtocol.KEY_ACTION_DOWN, code);
                byte[] up = ScrcpyProtocol.injectKeycode(ScrcpyProtocol.KEY_ACTION_UP, code);
                byte[] both = new byte[down.length + up.length];
                System.arraycopy(down, 0, both, 0, down.length);
                System.arraycopy(up, 0, both, down.length, up.length);
                return both;
            }
            case "text": {
                String text = msg.path("text").asText();
                if (text.isEmpty()) {
                    return null;
                }
                return ScrcpyProtocol.injectText(text);
            }
            case "power": {
                boolean on = msg.path("on").asBoolean(true);
                return ScrcpyProtocol.setScreenPowerMode(on ? ScrcpyProtocol.POWER_MODE_NORMAL : ScrcpyProtocol.POWER_MODE_OFF);
            }
            case "wake": {
                // down + up 一对（服务端只在 up 事件触发唤醒/返回）
                byte[] down = ScrcpyProtocol.backOrScreenOn(ScrcpyProtocol.KEY_ACTION_DOWN);
                byte[] up = ScrcpyProtocol.backOrScreenOn(ScrcpyProtocol.KEY_ACTION_UP);
                byte[] both = new byte[down.length + up.length];
                System.arraycopy(down, 0, both, 0, down.length);
                System.arraycopy(up, 0, both, down.length, up.length);
                return both;
            }
            case "rotate": {
                return ScrcpyProtocol.rotateDevice();
            }
            default:
                return null;
        }
    }

    // ------------------------------------------------------------------
    // 状态通知与关闭
    // ------------------------------------------------------------------

    /** 向浏览器发 JSON 状态事件（key-value 形式，第一个参数为 event 名） */
    public void sendJson(String event, Object... kv) {
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("event", event);
            for (int i = 0; i + 1 < kv.length; i += 2) {
                m.put(String.valueOf(kv[i]), kv[i + 1]);
            }
            String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(m);
            synchronized (ws) {
                if (!closed && ws.isOpen()) {
                    ws.sendMessage(new TextMessage(json));
                }
            }
        } catch (Exception e) {
            log.debug("发送 WS JSON 失败（会话可能已关闭）: {}", e.getMessage());
        }
    }

    /**
     * 结束会话：通知浏览器、杀进程、关 socket、移除 forward。
     * 幂等，可在任意线程调用。
     */
    public void stop(String reason) {
        if (closed) {
            return;
        }
        log.info("关闭远程控制会话: {} ({}), reason={}", deviceName, address, reason);

        // 先通知浏览器（sendJson 内部检查 closed，必须在置位之前发）
        sendJson("stopped", "reason", reason == null ? "会话已结束" : reason);

        closed = true;
        stopReason = reason;

        for (Thread t : new Thread[]{videoPump, stderrPump, controlDrain}) {
            if (t != null) {
                t.interrupt();
            }
        }
        closeQuietly(videoSocket);
        closeQuietly(controlSocket);
        if (adbProc != null) {
            adbProc.destroy();
            adbProc.destroyForcibly();
        }
        // 移除 forward（best effort）
        try {
            adbService.exec("-s", address, "forward", "--remove", "tcp:" + localPort);
        } catch (Exception ignored) {
        }
        if (ws.isOpen()) {
            try {
                ws.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
