package com.scroff.server.controller;

import com.scroff.server.entity.Device;
import com.scroff.server.remote.ScrcpySession;
import com.scroff.server.remote.ScrcpySessionService;
import com.scroff.server.repository.DeviceRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 远程控制页面。
 *
 * <p>路由：
 * <pre>
 * GET  /devices/{id}/remote          远程控制页面（canvas 投屏 + 虚拟按键）
 * POST /devices/{id}/remote/status   查询会话状态（AJAX JSON，给页面恢复用）
 * </pre>
 *
 * <p>真正的视频流与控制指令走 WebSocket：/ws/remote/{deviceId}，
 * 见 {@link com.scroff.server.remote.RemoteControlWebSocketHandler}。
 */
@Controller
@RequiredArgsConstructor
public class RemoteControlController {

    private final DeviceRepository deviceRepo;
    private final ScrcpySessionService sessionService;

    @GetMapping("/devices/{id}/remote")
    public String page(@PathVariable Long id, Model model, RedirectAttributes ra) {
        Optional<Device> opt = deviceRepo.findById(id);
        if (opt.isEmpty()) {
            ra.addFlashAttribute("err", "设备不存在: id=" + id);
            return "redirect:/devices";
        }
        Device d = opt.get();
        // Thymeleaf 模板只做简单 ${attr} 取值，这里全部拍平成简单属性
        model.addAttribute("deviceName", d.getName());
        model.addAttribute("deviceAddress", d.getAddress());
        model.addAttribute("deviceStatus", d.getStatus().name());
        model.addAttribute("deviceId", d.getId());
        return "remote";
    }

    /**
     * 会话状态查询（页面刷新/重连时用）。
     */
    @PostMapping(value = "/devices/{id}/remote/status", produces = "application/json;charset=UTF-8")
    @ResponseBody
    public Map<String, Object> status(@PathVariable Long id) {
        Map<String, Object> resp = new LinkedHashMap<>();
        ScrcpySession s = sessionService.getSession(id);
        resp.put("active", s != null && s.isStarted());
        if (s != null && s.isStarted()) {
            resp.put("width", s.getVideoWidth());
            resp.put("height", s.getVideoHeight());
            resp.put("frames", s.getFrameCount());
        }
        return resp;
    }
}
