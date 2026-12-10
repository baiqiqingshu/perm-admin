package com.perm.admin.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.util.Map;

/**
 * API 鉴权拦截器（注册到 /api/**）：解析 Bearer token -> AuthUser 放入 request attribute。
 * 鉴权关闭时全部放行；开启时默认拒绝（需登录），规则见下表：
 * <pre>
 * /api/auth/**                       放行（password 在控制器内要求登录）
 * GET  /api/config/meta              放行
 * POST /api/permissions/query        放行
 * /api/config, /api/config/reload    管理员（未登录 401 / 非管理员 403）
 * 其它 /api/**（含 /api/sql/**）     登录（未登录 401）
 * </pre>
 * 401/403 直接写 JSON 响应（{"error": msg}），不依赖异常处理器，保证对任何 handler 类型都一致。
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private static final String LOGIN_REQUIRED = "请先登录";
    private static final String ADMIN_REQUIRED = "需要管理员账户";

    private final AccountService accountService;
    private final SessionService sessionService;
    private final ObjectMapper mapper = new ObjectMapper();

    public AuthInterceptor(AccountService accountService, SessionService sessionService) {
        this.accountService = accountService;
        this.sessionService = sessionService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        accountService.refreshIfChanged();
        if (!accountService.enabled()) {
            return true;
        }

        AuthUser user = null;
        String token = AuthContext.bearerToken(request);
        String username = sessionService.resolve(token);
        if (username != null) {
            user = accountService.findUser(username);
            if (user == null) {
                // 账户已从文件中移除：会话作废
                sessionService.logout(token);
            }
        }
        if (user != null) {
            request.setAttribute(AuthContext.USER, user);
        }

        String path = pathOf(request);
        String method = request.getMethod();
        if (path.equals("/api/auth") || path.startsWith("/api/auth/")) {
            return true;
        }
        if ("GET".equalsIgnoreCase(method) && path.equals("/api/config/meta")) {
            return true;
        }
        if ("POST".equalsIgnoreCase(method) && path.equals("/api/permissions/query")) {
            return true;
        }
        if (path.equals("/api/config") || path.equals("/api/config/reload")) {
            if (user == null) {
                return deny(response, 401, LOGIN_REQUIRED);
            }
            if (!user.admin()) {
                return deny(response, 403, ADMIN_REQUIRED);
            }
            return true;
        }
        if (user == null) {
            return deny(response, 401, LOGIN_REQUIRED);
        }
        return true;
    }

    /** 用 servlet 容器已归一化/解码的路径（去掉 context-path、;参数、.. 等），并去掉末尾斜杠。 */
    private static String pathOf(HttpServletRequest request) {
        String path = request.getServletPath();
        String info = request.getPathInfo();
        if (info != null) {
            path = path + info;
        }
        if (path == null || path.isEmpty()) {
            return "/";
        }
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(0, end);
    }

    private boolean deny(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(mapper.writeValueAsString(Map.of("error", message)));
        return false;
    }
}
