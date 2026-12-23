package com.picturecreate.doccanvas.api;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.net.UnknownHostException;

import com.picturecreate.doccanvas.api.dto.AuthDtos.AuthResponse;
import com.picturecreate.doccanvas.api.dto.AuthDtos.RegisterRequest;
import com.picturecreate.doccanvas.common.Result;
import com.picturecreate.doccanvas.service.SetupService;
import com.picturecreate.doccanvas.service.UnauthorizedException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/**
 * 本地轻量版首次启动初始化接口。
 * 不开放注册，只允许在没有任何用户时创建第一个管理员。
 */
@RestController
@RequestMapping("/api/setup")
@Profile("lite")
public class SetupController {

    private final SetupService setupService;

    public SetupController(SetupService setupService) {
        this.setupService = setupService;
    }

    @GetMapping("/status")
    public Result<SetupStatus> status() {
        return Result.success(new SetupStatus(setupService.needsSetup()));
    }

    @PostMapping("/admin")
    public Result<AuthResponse> createAdmin(@Valid @RequestBody RegisterRequest request,
            HttpServletRequest httpRequest) {
        // 即使被反向代理或监听地址配置错误暴露到局域网，也只允许本机回环地址初始化管理员
        if (!isLoopback(httpRequest.getRemoteAddr())) {
            throw new UnauthorizedException("仅允许本机初始化管理员");
        }
        return Result.success(setupService.createAdmin(request));
    }

    private boolean isLoopback(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException exception) {
            return false;
        }
    }

    public record SetupStatus(boolean needsSetup) {
    }
}
