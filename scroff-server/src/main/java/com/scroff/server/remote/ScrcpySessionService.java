package com.scroff.server.remote;

import com.scroff.server.entity.Device;
import com.scroff.server.repository.DeviceRepository;
import com.scroff.server.service.AdbService;
import com.scroff.server.service.DeviceManager;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.WebSocketSession;

import java.io.File;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 远程控制会话管理：每台设备同时只允许一个活动会话。
 *
 * <p>职责：
 * <ul>
 *   <li>会话创建（异步，建链要数秒）/查询/关闭</li>
 *   <li>scrcpy-server.jar 从 classpath 解压到临时目录（fat jar 内不能直接当文件 push）</li>
 *   <li>空闲本地端口分配与 scid 生成</li>
 *   <li>应用关闭时清理所有会话</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ScrcpySessionService {

    /** classpath 里的 scrcpy server jar（与 ScrcpyProtocol.SERVER_VERSION 对应） */
    private static final String SERVER_JAR_RESOURCE = "scrcpy/scrcpy-server-v2.7.jar";

    private final AdbService adbService;
    private final com.scroff.server.config.ScroffProperties props;
    private final DeviceRepository deviceRepo;
    private final DeviceManager deviceManager;

    private final Map<Long, ScrcpySession> sessions = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "scrcpy-session");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger scidCounter = new AtomicInteger(ThreadLocalRandom.current().nextInt());

    /** 解压出来的 server jar（懒加载，复用） */
    private volatile File extractedJar;

    public ScrcpySession getSession(Long deviceId) {
        return sessions.get(deviceId);
    }

    /**
     * 发起远程控制会话（异步执行）。结果通过 WebSocket JSON 事件通知浏览器：
     * started / stopped。
     */
    public void startSessionAsync(Long deviceId, WebSocketSession ws) {
        executor.submit(() -> {
            // 同设备已有活动会话 → 拒绝
            ScrcpySession existing = sessions.get(deviceId);
            if (existing != null && existing.isStarted()) {
                busy(ws, "该设备已有远程控制会话进行中（一个人操作一台设备）");
                return;
            }
            // 原子占位：防止两个标签页同时通过检查、并发建链
            ScrcpySession reserved = new ScrcpySession(deviceId, "", "", adbService, null, 0, 0, ws, props);
            ScrcpySession prev = sessions.putIfAbsent(deviceId, reserved);
            if (prev != null) {
                busy(ws, "该设备正在建立远程控制连接，请稍后再试");
                return;
            }

            Device device = deviceRepo.findById(deviceId).orElse(null);
            if (device == null) {
                sessions.remove(deviceId, reserved);
                stopped(ws, "设备不存在: id=" + deviceId);
                return;
            }

            ScrcpySession session = null;
            try {
                // 建链前先确保 adb 连接（幂等 connect）
                deviceManager.ensureConnected(device);
                Device fresh = deviceRepo.findById(deviceId).orElse(device);
                if (fresh.getStatus() == Device.Status.OFFLINE || fresh.getStatus() == Device.Status.ERROR) {
                    throw new java.io.IOException("设备连接失败: "
                            + (fresh.getLastError() == null ? fresh.getStatus() : fresh.getLastError()));
                }

                int scid = nextScid();
                int localPort = findFreePort();
                File jar = ensureServerJar();

                ScrcpySession s = new ScrcpySession(
                        deviceId, fresh.getName(), fresh.getAddress(),
                        adbService, jar, scid, localPort, ws, props);
                // 替换占位会话（期间若有新连接请求，会命中上面的 busy 检查）
                sessions.put(deviceId, s);
                session = s;
                session.start();
                log.info("远程控制会话创建成功: {} ({}), sessions={}", fresh.getName(), fresh.getAddress(), sessions.size());
            } catch (Exception e) {
                sessions.remove(deviceId);
                if (session != null) {
                    session.stop("建链失败: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getName()));
                }
                log.warn("远程控制会话创建失败: id={} {}: {}", deviceId, device.getName(), e.getMessage(), e);
                stopped(ws, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        });
    }

    /** 关闭指定设备会话（WS 断开时调用） */
    public void closeSession(Long deviceId, String reason) {
        ScrcpySession s = sessions.remove(deviceId);
        if (s != null) {
            s.stop(reason);
        }
    }

    /** 通知浏览器会话失败并断开其 WS（用于拒绝/建链失败场景，这类连接没有会话归属） */
    private void busy(WebSocketSession ws, String reason) {
        new ScrcpySession(0, "", "", adbService, null, 0, 0, ws, props).sendJson("stopped", "reason", reason);
        closeWsQuietly(ws);
    }

    private void stopped(WebSocketSession ws, String reason) {
        new ScrcpySession(0, "", "", adbService, null, 0, 0, ws, props).sendJson("stopped", "reason", reason);
        closeWsQuietly(ws);
    }

    private void closeWsQuietly(WebSocketSession ws) {
        try {
            ws.close();
        } catch (Exception ignored) {
        }
    }

    private int nextScid() {
        // 31-bit 正整数，转 hex 后即 socket 名后缀
        return scidCounter.incrementAndGet() & 0x7FFFFFFF;
    }

    private int findFreePort() throws java.io.IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    /**
     * 把 classpath 里的 scrcpy-server jar 解压到系统临时目录（只做一次，复用）。
     */
    private File ensureServerJar() throws java.io.IOException {
        File jar = extractedJar;
        if (jar != null && jar.isFile() && jar.length() > 0) {
            return jar;
        }
        synchronized (this) {
            if (extractedJar != null && extractedJar.isFile() && extractedJar.length() > 0) {
                return extractedJar;
            }
            File tmp = Files.createTempDirectory("scroff-scrcpy").toFile();
            File out = new File(tmp, "scrcpy-server.jar");
            try (InputStream in = new ClassPathResource(SERVER_JAR_RESOURCE).getInputStream()) {
                Files.copy(in, out.toPath());
            }
            out.deleteOnExit();
            extractedJar = out;
            log.info("scrcpy-server jar 已解压: {} ({} bytes)", out.getAbsolutePath(), out.length());
            return out;
        }
    }

    @PreDestroy
    public void shutdown() {
        log.info("应用关闭，清理 {} 个远程控制会话", sessions.size());
        for (Map.Entry<Long, ScrcpySession> e : sessions.entrySet()) {
            try {
                e.getValue().stop("服务关闭");
            } catch (Exception ignored) {
            }
        }
        sessions.clear();
        executor.shutdownNow();
    }
}
