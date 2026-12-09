package com.scroff.server.config;

import com.scroff.server.remote.RemoteControlWebSocketHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * WebSocket 配置：注册远程控制端点 /ws/remote/{deviceId}。
 *（Spring Boot 3 的 Tomcat 已内置 WS 支持，只需 starter-websocket 依赖 + 此注册）
 */
@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

    private final RemoteControlWebSocketHandler remoteControlHandler;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(remoteControlHandler, "/ws/remote/*")
                .setAllowedOriginPatterns("*");
    }
}
