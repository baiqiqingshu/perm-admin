package com.perm.admin.auth;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 请求级别的当前用户访问工具：AuthInterceptor 解析 token 后把 AuthUser 放入 request attribute。
 */
public final class AuthContext {

    /** request attribute 名：当前登录的 AuthUser（未登录或鉴权关闭时不存在） */
    public static final String USER = "perm.admin.auth.user";

    private AuthContext() {
    }

    /** 当前请求的登录用户；未登录或鉴权关闭返回 null。 */
    public static AuthUser user(HttpServletRequest request) {
        Object u = request.getAttribute(USER);
        return u instanceof AuthUser au ? au : null;
    }

    /** 解析 Authorization: Bearer &lt;token&gt;；无或格式不符返回 null。 */
    public static String bearerToken(HttpServletRequest request) {
        String h = request.getHeader("Authorization");
        if (h == null) {
            return null;
        }
        h = h.trim();
        if (h.length() > 7 && h.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String t = h.substring(7).trim();
            return t.isEmpty() ? null : t;
        }
        return null;
    }
}
