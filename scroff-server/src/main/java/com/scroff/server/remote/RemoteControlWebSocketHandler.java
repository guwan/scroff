package com.scroff.server.remote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * 远程控制 WebSocket 端点：/ws/remote/{deviceId}
 *
 * <p>文本消息为 JSON 控制指令（触摸/按键/滚轮/文本），二进制消息只有服务端
 * → 浏览器方向（视频流）。生命周期：
 * <ul>
 *   <li>afterConnectionEstablished：发起会话建链（异步）</li>
 *   <li>handleTextMessage：转发控制指令到当前会话</li>
 *   <li>afterConnectionClosed / handleTransportError：结束会话</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RemoteControlWebSocketHandler extends TextWebSocketHandler {

    private static final String PATH_PREFIX = "/ws/remote/";
    private static final String ATTR_DEVICE_ID = "scroff.deviceId";

    private final ScrcpySessionService sessionService;
    private final ObjectMapper objectMapper;

    @Override
    public void afterConnectionEstablished(WebSocketSession ws) {
        Long deviceId = parseDeviceId(ws);
        if (deviceId == null) {
            try {
                ws.close(CloseStatus.BAD_DATA.withReason("URL 需要是 /ws/remote/{deviceId}"));
            } catch (Exception ignored) {
            }
            return;
        }
        ws.getAttributes().put(ATTR_DEVICE_ID, deviceId);
        log.debug("远程控制 WS 连接: deviceId={}, sessionId={}", deviceId, ws.getId());
        sessionService.startSessionAsync(deviceId, ws);
    }

    @Override
    protected void handleTextMessage(WebSocketSession ws, TextMessage message) {
        Long deviceId = (Long) ws.getAttributes().get(ATTR_DEVICE_ID);
        if (deviceId == null) {
            return;
        }
        ScrcpySession session = sessionService.getSession(deviceId);
        if (session == null || !session.isStarted()) {
            return; // 建链中或已结束，忽略
        }
        try {
            JsonNode node = objectMapper.readTree(message.getPayload());
            session.handleClientMessage(node);
        } catch (Exception e) {
            log.debug("忽略非法 WS 消息: {}", e.getMessage());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession ws, CloseStatus status) {
        Long deviceId = (Long) ws.getAttributes().get(ATTR_DEVICE_ID);
        if (deviceId != null) {
            log.debug("远程控制 WS 断开: deviceId={}, status={}", deviceId, status);
            // 只有会话真正属于这个 WS 才关闭，避免被拒绝的第二个标签页误杀活动会话
            ScrcpySession session = sessionService.getSession(deviceId);
            if (session != null && session.getWs() == ws) {
                sessionService.closeSession(deviceId, "浏览器连接断开");
            }
        }
    }

    @Override
    public void handleTransportError(WebSocketSession ws, Throwable ex) {
        Long deviceId = (Long) ws.getAttributes().get(ATTR_DEVICE_ID);
        if (deviceId != null) {
            log.debug("远程控制 WS 传输错误: deviceId={}, {}", deviceId, ex.getMessage());
            ScrcpySession session = sessionService.getSession(deviceId);
            if (session != null && session.getWs() == ws) {
                sessionService.closeSession(deviceId, "连接异常: " + ex.getMessage());
            }
        }
    }

    private Long parseDeviceId(WebSocketSession ws) {
        String uri = ws.getUri() != null ? ws.getUri().getPath() : "";
        if (!uri.startsWith(PATH_PREFIX)) {
            return null;
        }
        try {
            return Long.parseLong(uri.substring(PATH_PREFIX.length()));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
