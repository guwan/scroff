package com.scroff.server.controller;

import com.scroff.server.config.ScroffProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import jakarta.servlet.http.HttpSession;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 控制台登录/注销。账号密码来自 scroff.auth.* 配置（application-local.yml 可覆盖）。
 */
@Controller
@RequiredArgsConstructor
public class AuthController {

    private final ScroffProperties props;

    @GetMapping("/login")
    public String loginPage(@RequestParam(required = false) String error,
                            @RequestParam(required = false) String next,
                            Model model, HttpSession session) {
        if (session.getAttribute(com.scroff.server.config.AuthFilter.SESSION_KEY) != null) {
            return "redirect:/";
        }
        model.addAttribute("error", error != null);
        model.addAttribute("next", next == null ? "" : next);
        return "login";
    }

    @PostMapping("/login")
    public String doLogin(@RequestParam(required = false) String username,
                          @RequestParam(required = false) String password,
                          @RequestParam(required = false) String next,
                          HttpSession session) {
        var auth = props.getAuth();
        boolean ok = constEq(username, auth.getUsername()) && constEq(password, auth.getPassword());
        if (!ok) {
            String target = "/login?error=1";
            if (isSafeNext(next)) {
                target += "&next=" + URLEncoder.encode(next, StandardCharsets.UTF_8);
            }
            return "redirect:" + target;
        }
        session.setAttribute(com.scroff.server.config.AuthFilter.SESSION_KEY, auth.getUsername());
        if (isSafeNext(next)) {
            return "redirect:" + next;
        }
        return "redirect:/";
    }

    @GetMapping("/logout")
    public String logout(HttpSession session) {
        session.invalidate();
        return "redirect:/login";
    }

    /** 只允许站内相对路径，防 open redirect */
    private boolean isSafeNext(String next) {
        return next != null && next.startsWith("/") && !next.startsWith("//");
    }

    /** 恒定时间比较，避免时序侧信道 */
    private boolean constEq(String a, String b) {
        byte[] x = (a == null ? "" : a).getBytes(StandardCharsets.UTF_8);
        byte[] y = (b == null ? "" : b).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(x, y);
    }
}
