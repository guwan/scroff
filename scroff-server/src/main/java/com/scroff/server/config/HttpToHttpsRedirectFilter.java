package com.scroff.server.config;

import com.scroff.server.config.ScroffProperties.Https;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * HTTP → HTTPS 自动跳转过滤器（scroff.https.redirect-http=true 时生效）。
 *
 * <p>8880(HTTP) 与 8443(HTTPS) 是两个独立连接器，Tomcat 不会自动互跳。
 * 本过滤器让 HTTP 端口的 GET/HEAD 请求 302 跳转到 https://同IP:8443，
 * 浏览器访问 http://IP:8880/devices 会自动落到 HTTPS 页面（满足 WebCodecs
 * 安全上下文要求）。POST/PUT 等写请求不跳转，避免破坏脚本/健康检查调用。
 *
 * <p>Order(-100)：必须先于 AuthFilter(Order(0)) 执行——登录密码要经 HTTPS 传输，
 * 不能在明文 HTTP 上先弹登录页。
 */
@Component
@Order(-100)
@RequiredArgsConstructor
public class HttpToHttpsRedirectFilter implements Filter {

    private final ScroffProperties props;

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest request = (HttpServletRequest) req;
        HttpServletResponse response = (HttpServletResponse) res;
        Https cfg = props.getHttps();

        boolean redirectable = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
        if (!request.isSecure() && cfg.isEnabled() && cfg.isRedirectHttp() && redirectable) {
            String query = request.getQueryString();
            String location = "https://" + request.getServerName() + ":" + cfg.getPort()
                    + request.getRequestURI()
                    + (query == null || query.isEmpty() ? "" : "?" + query);
            response.setStatus(HttpStatus.FOUND.value());
            response.setHeader("Location", location);
            return;
        }
        chain.doFilter(req, res);
    }
}
