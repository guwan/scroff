package com.scroff.server.config;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 控制台登录过滤器：未登录访问任何页面一律 302 到 /login。
 *
 * <p>放行名单：/login、/logout、静态资源 /css/**、/js/**、favicon。
 * WebSocket 握手（/ws/remote/**）也是 HTTP GET，浏览器同源握手会自动带
 * Session Cookie，登录后即可正常建立。
 *
 * <p>注意 Order：本过滤器在 HttpToHttpsRedirectFilter（Order(-100)）之后执行，
 * 保证 HTTP 端口先跳 HTTPS 再做认证，避免密码在明文 HTTP 上传输。
 */
@Component
@Order(0)
@RequiredArgsConstructor
public class AuthFilter implements Filter {

    /** Session 里标记已登录的属性名 */
    public static final String SESSION_KEY = "authUser";

    private static final String[] PUBLIC_PATHS = {"/login", "/logout", "/css/", "/js/", "/favicon.ico"};

    private final ScroffProperties props;

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest request = (HttpServletRequest) req;
        HttpServletResponse response = (HttpServletResponse) res;
        String path = request.getRequestURI();

        if (isPublic(path)) {
            chain.doFilter(req, res);
            return;
        }

        HttpSession session = request.getSession(false);
        if (session != null && session.getAttribute(SESSION_KEY) != null) {
            chain.doFilter(req, res);
            return;
        }

        // 未登录：跳登录页；GET 请求记住原始地址，登录后回跳
        String next = "";
        if ("GET".equals(request.getMethod()) && !"/".equals(path)) {
            String query = request.getQueryString();
            next = path + (query == null || query.isEmpty() ? "" : "?" + query);
        }
        String target = "/login";
        if (!next.isEmpty()) {
            target += "?next=" + URLEncoder.encode(next, StandardCharsets.UTF_8);
        }
        response.sendRedirect(target);
    }

    private boolean isPublic(String path) {
        for (String p : PUBLIC_PATHS) {
            if (path.equals(p) || path.startsWith(p)) {
                return true;
            }
        }
        return false;
    }
}
