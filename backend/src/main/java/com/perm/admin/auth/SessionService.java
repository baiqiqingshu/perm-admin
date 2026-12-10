package com.perm.admin.auth;

import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存会话：token -> username。闲置 12 小时过期（每次有效访问滑动续期），重启即失效。
 */
@Service
public class SessionService {

    private static final long IDLE_MILLIS = 12L * 60 * 60 * 1000;
    private static final int MAX_TOKEN_LEN = 128;

    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();

    private static final class Session {
        final String username;
        volatile long lastAccess;

        Session(String username, long now) {
            this.username = username;
            this.lastAccess = now;
        }
    }

    /** 创建会话并返回 token（32 字节随机，base64url）。 */
    public String create(String username) {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(e -> now - e.getValue().lastAccess > IDLE_MILLIS);
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        sessions.put(token, new Session(username, now));
        return token;
    }

    /** token 有效则续期并返回用户名，否则返回 null。 */
    public String resolve(String token) {
        if (token == null || token.isEmpty() || token.length() > MAX_TOKEN_LEN) {
            return null;
        }
        Session s = sessions.get(token);
        if (s == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (now - s.lastAccess > IDLE_MILLIS) {
            sessions.remove(token, s);
            return null;
        }
        s.lastAccess = now;
        return s.username;
    }

    public void logout(String token) {
        if (token != null && !token.isEmpty() && token.length() <= MAX_TOKEN_LEN) {
            sessions.remove(token);
        }
    }

    /** 废弃该用户除 keepToken 外的全部会话（改密码后调用）。 */
    public void invalidateOthers(String username, String keepToken) {
        sessions.entrySet().removeIf(e -> e.getValue().username.equals(username)
                && !e.getKey().equals(keepToken));
    }
}
