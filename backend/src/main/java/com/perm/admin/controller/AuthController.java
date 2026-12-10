package com.perm.admin.controller;

import com.perm.admin.auth.AccountService;
import com.perm.admin.auth.AuthContext;
import com.perm.admin.auth.AuthUser;
import com.perm.admin.auth.SessionService;
import com.perm.admin.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 编辑账户登录/会话接口。拦截器对 /api/auth/** 一律放行，需要登录的接口（password）在此内部校验。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    public record LoginRequest(String username, String password) {
    }

    public record PasswordRequest(String oldPassword, String newPassword) {
    }

    private final AccountService accountService;
    private final SessionService sessionService;

    public AuthController(AccountService accountService, SessionService sessionService) {
        this.accountService = accountService;
        this.sessionService = sessionService;
    }

    /** 始终 200；可带可不带 token。 */
    @GetMapping("/status")
    public Map<String, Object> status(HttpServletRequest request) {
        accountService.refreshIfChanged();
        Map<String, Object> m = new LinkedHashMap<>();
        boolean enabled = accountService.enabled();
        AuthUser user = enabled ? AuthContext.user(request) : null;
        m.put("enabled", enabled);
        m.put("loggedIn", user != null);
        m.put("user", user == null ? null : view(user));
        return m;
    }

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody LoginRequest req) {
        accountService.refreshIfChanged();
        if (!accountService.enabled()) {
            throw ApiException.badRequest("未启用账户登录");
        }
        AuthUser user = accountService.authenticate(req.username(), req.password());
        if (user == null) {
            throw new ApiException(401, "用户名或密码错误");
        }
        String token = sessionService.create(user.username());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("token", token);
        m.put("user", view(user));
        return m;
    }

    /** 无 token / 坏 token 也返回 200。 */
    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request) {
        sessionService.logout(AuthContext.bearerToken(request));
        return Map.of("ok", true);
    }

    @PostMapping("/password")
    public Map<String, Object> password(@RequestBody PasswordRequest req, HttpServletRequest request) {
        accountService.refreshIfChanged();
        if (!accountService.enabled()) {
            throw ApiException.badRequest("未启用账户登录");
        }
        AuthUser user = AuthContext.user(request);
        if (user == null) {
            throw new ApiException(401, "请先登录");
        }
        accountService.changePassword(user.username(), req.oldPassword(), req.newPassword());
        sessionService.invalidateOthers(user.username(), AuthContext.bearerToken(request));
        return Map.of("ok", true);
    }

    /** 用户视图：projects/environments/scopes 永远是数组（空 = 不限制）。 */
    private static Map<String, Object> view(AuthUser u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("username", u.username());
        m.put("admin", u.admin());
        m.put("projects", u.projects());
        m.put("environments", u.environments());
        m.put("scopes", u.scopes());
        return m;
    }
}
