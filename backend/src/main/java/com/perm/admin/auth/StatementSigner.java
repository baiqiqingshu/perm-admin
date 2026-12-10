package com.perm.admin.auth;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/**
 * 预览语句签名：sig = {@code <签发 epoch 秒>.<base64url(HMAC-SHA256(随机密钥, 规范串))>}。
 * 规范串绑定 username + 权限摘要（admin/projects/environments/scopes）+ dbCode + prepared + params + 签发时间戳。
 * <ul>
 *   <li>密钥每次启动随机生成，重启后旧预览失效；</li>
 *   <li>权限摘要使得账户权限一旦变化（如手改 accounts.json 收回权限），此前签发的 sig 全部失效；</li>
 *   <li>sig 有效期 {@link #SIG_TTL_SECONDS}，过期后需重新预览。</li>
 * </ul>
 * execute 只执行带有效签名的语句，防止登录用户绕过 preview 的范围校验直接提交任意 SQL。
 */
@Component
public class StatementSigner {

    /** 验签结果：先验 HMAC（INVALID），HMAC 通过后才区分是否过期（EXPIRED），避免泄露信息。 */
    public enum Result {
        OK, INVALID, EXPIRED
    }

    /** sig 有效期（秒）：60 分钟 */
    public static final long SIG_TTL_SECONDS = 60L * 60;
    /** 允许的时钟回拨容差（秒），HMAC 通过但时间戳在未来超过该值视为无效 */
    private static final long CLOCK_SKEW_SECONDS = 60L;
    private static final String ALGORITHM = "HmacSHA256";

    private final byte[] key = new byte[32];

    public StatementSigner() {
        new SecureRandom().nextBytes(key);
    }

    /** 当前 epoch 秒；可被子类覆盖以便控制时间。 */
    protected long nowSeconds() {
        return Instant.now().getEpochSecond();
    }

    public String sign(AuthUser user, String dbCode, String prepared, List<?> params) {
        long ts = nowSeconds();
        return ts + "." + mac(user, dbCode, prepared, params, ts);
    }

    public Result verify(AuthUser user, String dbCode, String prepared, List<?> params, String sig) {
        if (sig == null) {
            return Result.INVALID;
        }
        int dot = sig.indexOf('.');
        if (dot <= 0 || dot == sig.length() - 1 || dot > 12) {
            return Result.INVALID;
        }
        for (int i = 0; i < dot; i++) {
            char c = sig.charAt(i);
            if (c < '0' || c > '9') {
                return Result.INVALID;
            }
        }
        long ts = Long.parseLong(sig.substring(0, dot));
        String expected = mac(user, dbCode, prepared, params, ts);
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                sig.substring(dot + 1).getBytes(StandardCharsets.UTF_8))) {
            return Result.INVALID;
        }
        long age = nowSeconds() - ts;
        if (age > SIG_TTL_SECONDS) {
            return Result.EXPIRED;
        }
        if (age < -CLOCK_SKEW_SECONDS) {
            return Result.INVALID;
        }
        return Result.OK;
    }

    private String mac(AuthUser user, String dbCode, String prepared, List<?> params, long ts) {
        byte[] mac = hmac(canonical(user, dbCode, prepared, params, ts));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac);
    }

    /**
     * 规范串：每个字段带长度前缀，null 与空串用不同标记，参数数量显式编码，避免拼接歧义。
     * 参数在预览阶段只会是 String 或 null；其它类型使用独立标记（因此客户端篡改类型必然验签失败）。
     */
    private static String canonical(AuthUser user, String dbCode, String prepared, List<?> params, long ts) {
        StringBuilder sb = new StringBuilder(192);
        field(sb, user.username());
        field(sb, permissionDigest(user));
        field(sb, dbCode);
        field(sb, prepared);
        if (params == null) {
            sb.append("L-;");
        } else {
            sb.append('L').append(params.size()).append(';');
            for (Object p : params) {
                if (p == null) {
                    sb.append("N;");
                } else if (p instanceof String s) {
                    sb.append('S').append(s.length()).append(':').append(s).append(';');
                } else {
                    String s = String.valueOf(p);
                    sb.append('O').append(s.length()).append(':').append(s).append(';');
                }
            }
        }
        sb.append('T').append(ts).append(';');
        return sb.toString();
    }

    /** 权限摘要：admin + 排序后的 projects/environments/scopes，各元素带长度前缀。 */
    private static String permissionDigest(AuthUser user) {
        StringBuilder sb = new StringBuilder(64);
        sb.append(user.admin() ? "A1;" : "A0;");
        sortedList(sb, "P", user.projects());
        sortedList(sb, "E", user.environments());
        sortedList(sb, "C", user.scopes());
        return sb.toString();
    }

    private static void sortedList(StringBuilder sb, String tag, List<String> items) {
        List<String> sorted = new ArrayList<>(items);
        Collections.sort(sorted);
        sb.append(tag).append(sorted.size()).append('[');
        for (String s : sorted) {
            sb.append(s.length()).append(':').append(s).append(';');
        }
        sb.append(']');
    }

    private static void field(StringBuilder sb, String s) {
        if (s == null) {
            sb.append("N;");
        } else {
            sb.append('S').append(s.length()).append(':').append(s).append(';');
        }
    }

    private byte[] hmac(String data) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key, ALGORITHM));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC 签名失败: " + e.getMessage(), e);
        }
    }
}
