package com.perm.admin.auth;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.perm.admin.auth.AccountModel.Account;
import com.perm.admin.common.ApiException;
import com.perm.admin.config.ConfigService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 编辑账户（accounts.json）加载 / mtime 热加载 / 密码校验 / 改密码回写。
 * <p>
 * 路径解析（先命中先用）：PERM_ACCOUNTS 环境变量 > perm.accounts 属性 >
 * permissions.json 同目录 accounts.json > ./accounts.json > ./config/accounts.json >
 * ../config/accounts.json > jpackage.app-path(exe) 同目录 accounts.json。
 * 显式指定（env/属性）的路径即使文件不存在也视为"无账户文件"（不启用、不报错）。
 * <p>
 * 启用条件：文件存在且至少 1 个有效账户（有 username 和 password）。
 * 失败关闭：启动时文件损坏 -> 视为"启用但无有效账户"；运行中热加载遇到损坏 -> 保留上一份有效账户并 warn。
 */
@Service
public class AccountService {

    private static final Logger log = LoggerFactory.getLogger(AccountService.class);

    private static final String FILE_NAME = "accounts.json";
    private static final String PBKDF2_TAG = "pbkdf2";
    private static final int PBKDF2_ITERATIONS = 120000;
    private static final int PBKDF2_MAX_ITERATIONS = 5_000_000;
    private static final int SALT_BYTES = 16;
    private static final int HASH_BITS = 256;
    private static final int MIN_PASSWORD_LEN = 6;
    private static final int MAX_PASSWORD_LEN = 64;

    /** 单值写法（"projects": "erp"）也按单元素数组接受，减少手写 JSON 时因类型笔误导致整个文件失败关闭 */
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY);
    private final SecureRandom random = new SecureRandom();
    private final ConfigService configService;
    private final Environment environment;

    private volatile State state = State.NONE;
    private volatile boolean missingWarned;

    public AccountService(ConfigService configService, Environment environment) {
        this.configService = configService;
        this.environment = environment;
    }

    /** 已校验、归一化的账户条目 */
    private record Entry(String username, String password, boolean admin,
                         List<String> projects, List<String> environments, List<String> scopes) {
    }

    /** 当前账户状态快照：path 为已解析的账户文件路径（可能尚不存在），mtime/size 为最近一次读取（或回写）时的文件指纹 */
    private record State(Path path, FileTime mtime, long size, boolean enabled, Map<String, Entry> accounts) {
        static final State NONE = new State(null, null, 0L, false, Map.of());
    }

    @PostConstruct
    public void init() {
        reload();
    }

    // ---------- 对外查询 ----------

    /** 鉴权是否启用。 */
    public boolean enabled() {
        return state.enabled;
    }

    /** 当前账户文件路径；未找到为 null。 */
    public Path accountsPath() {
        return state.path;
    }

    /** 按用户名取账户视图（不含密码）；不存在返回 null。 */
    public AuthUser findUser(String username) {
        if (username == null) {
            return null;
        }
        Entry e = state.accounts.get(username);
        return e == null ? null : toUser(e);
    }

    /** 校验用户名密码；成功返回账户视图，失败返回 null（不区分用户名错误还是密码错误）。 */
    public AuthUser authenticate(String username, String password) {
        String name = username == null ? "" : username.trim();
        Entry e = state.accounts.get(name);
        if (e == null) {
            // 对不存在的账户也做一次常量时间比较，减弱用户名枚举的时序差异
            verifyPassword("x", password);
            return null;
        }
        return verifyPassword(e.password, password) ? toUser(e) : null;
    }

    // ---------- 加载 / 热加载 ----------

    /** 重新解析路径并强制重新加载（POST /api/config/reload 与启动时调用）。 */
    public synchronized void reload() {
        State prev = state;
        Path p = resolvePath();
        missingWarned = false;
        if (p == null) {
            state = State.NONE;
            log.info("未找到 {}，账户鉴权未启用", FILE_NAME);
            return;
        }
        if (!Files.isRegularFile(p)) {
            state = new State(p, null, 0L, false, Map.of());
            log.info("账户文件不存在，账户鉴权未启用: {}", p);
            return;
        }
        load(p, prev);
    }

    /** 比较账户文件指纹（mtime + 大小），变化则重载；文件被删除时保留现有账户。 */
    public void refreshIfChanged() {
        State s = state;
        Path p = s.path;
        if (p == null) {
            return;
        }
        BasicFileAttributes a;
        try {
            a = Files.readAttributes(p, BasicFileAttributes.class);
        } catch (IOException e) {
            if (s.mtime != null && !missingWarned) {
                missingWarned = true;
                log.warn("账户文件已不存在，保留内存中的账户直到重启或重新加载配置: {}", p);
            }
            return;
        }
        if (!a.isRegularFile()) {
            return;
        }
        missingWarned = false;
        if (Objects.equals(a.lastModifiedTime(), s.mtime) && a.size() == s.size) {
            return;
        }
        synchronized (this) {
            State cur = state;
            if (cur.path == null || !Files.isRegularFile(cur.path)) {
                return;
            }
            try {
                BasicFileAttributes now = Files.readAttributes(cur.path, BasicFileAttributes.class);
                if (Objects.equals(now.lastModifiedTime(), cur.mtime) && now.size() == cur.size) {
                    return;
                }
            } catch (IOException e) {
                return;
            }
            log.info("检测到账户文件变化，重新加载: {}", cur.path);
            load(cur.path, cur);
        }
    }

    private void load(Path p, State prev) {
        FileTime mtime = null;
        long size = 0L;
        AccountModel model = null;
        String error = null;
        try {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
            mtime = a.lastModifiedTime();
            size = a.size();
            model = mapper.readValue(Files.readAllBytes(p), AccountModel.class);
        } catch (IOException e) {
            error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
        if (model == null && error == null) {
            error = "账户文件内容为空";
        }
        if (error != null) {
            if (prev.enabled && !prev.accounts.isEmpty()) {
                log.warn("账户文件解析失败，保留上一份有效账户: {} - {}", p, error);
                state = new State(p, mtime, size, true, prev.accounts);
            } else {
                // 失败关闭：启用但无任何有效账户 -> 所有人只读，admin 功能不可用
                log.error("账户文件解析失败，已按失败关闭处理（所有人只读，管理员功能不可用）: {} - {}", p, error);
                state = new State(p, mtime, size, true, Map.of());
            }
            return;
        }

        Map<String, Entry> accounts = new LinkedHashMap<>();
        if (model.accounts != null) {
            int idx = 0;
            for (Account a : model.accounts) {
                idx++;
                if (a == null) {
                    continue;
                }
                String username = a.username == null ? null : a.username.trim();
                if (!ConfigService.hasText(username) || !ConfigService.hasText(a.password)) {
                    log.warn("账户文件第 {} 个账户缺少 username 或 password，已忽略", idx);
                    continue;
                }
                if (accounts.containsKey(username)) {
                    log.warn("账户文件存在重复用户名 {}，取第一个，已忽略后续", username);
                    continue;
                }
                accounts.put(username, new Entry(username, a.password, Boolean.TRUE.equals(a.admin),
                        clean(a.projects), clean(a.environments), clean(a.scopes)));
            }
        }
        if (accounts.isEmpty()) {
            log.warn("账户文件无有效账户，账户鉴权未启用: {}", p);
            state = new State(p, mtime, size, false, Map.of());
        } else {
            log.info("账户文件加载成功: {}（{} 个账户）", p, accounts.size());
            state = new State(p, mtime, size, true, Map.copyOf(accounts));
        }
    }

    private static List<String> clean(List<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw != null) {
            for (String s : raw) {
                if (s != null && !s.isBlank() && !out.contains(s.trim())) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }

    private AuthUser toUser(Entry e) {
        return new AuthUser(e.username, e.admin, e.projects, e.environments, e.scopes);
    }

    private Path resolvePath() {
        String env = System.getenv("PERM_ACCOUNTS");
        if (ConfigService.hasText(env)) {
            return explicit(env);
        }
        String prop = environment.getProperty("perm.accounts");
        if (ConfigService.hasText(prop)) {
            return explicit(prop);
        }
        Path cfg = configService.configPath();
        if (cfg != null && cfg.getParent() != null) {
            Path p = cfg.getParent().resolve(FILE_NAME);
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        for (String candidate : new String[]{"accounts.json", "config/accounts.json", "../config/accounts.json"}) {
            Path p = Path.of(candidate).toAbsolutePath().normalize();
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        String appPath = System.getProperty("jpackage.app-path");
        if (ConfigService.hasText(appPath)) {
            Path parent = Path.of(appPath).toAbsolutePath().normalize().getParent();
            if (parent != null) {
                Path p = parent.resolve(FILE_NAME);
                if (Files.isRegularFile(p)) {
                    return p;
                }
            }
        }
        return null;
    }

    private Path explicit(String value) {
        try {
            return Path.of(value.trim()).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            log.warn("账户文件路径无效: {} - {}", value, e.getMessage());
            return null;
        }
    }

    // ---------- 修改密码 ----------

    /**
     * 修改本账户密码并回写 accounts.json：只改目标账户的 password 节点，其余字段原样保留。
     * 成功后内存账户与文件指纹同步更新（避免被自己的写入触发重复重载）。
     */
    public synchronized void changePassword(String username, String oldPassword, String newPassword) {
        refreshIfChanged();
        State s = state;
        Entry e = username == null ? null : s.accounts.get(username);
        if (e == null) {
            throw new ApiException(401, "账户不存在或已失效，请重新登录");
        }
        if (oldPassword == null || newPassword == null) {
            throw ApiException.badRequest("原密码和新密码不能为空");
        }
        if (!verifyPassword(e.password, oldPassword)) {
            throw ApiException.badRequest("原密码错误");
        }
        if (newPassword.length() < MIN_PASSWORD_LEN || newPassword.length() > MAX_PASSWORD_LEN) {
            throw ApiException.badRequest("新密码长度需为 " + MIN_PASSWORD_LEN + "-" + MAX_PASSWORD_LEN + " 位");
        }
        if (newPassword.equals(oldPassword)) {
            throw ApiException.badRequest("新密码不能与原密码相同");
        }
        Path p = s.path;
        if (p == null || !Files.isRegularFile(p)) {
            throw new ApiException(500, "账户文件不存在，无法保存新密码: " + p);
        }

        String hash = hashPassword(newPassword);
        writePassword(p, username, hash);

        Map<String, Entry> updated = new LinkedHashMap<>(s.accounts);
        updated.put(username, new Entry(e.username, hash, e.admin, e.projects, e.environments, e.scopes));
        FileTime mtime = null;
        long size = 0L;
        try {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
            mtime = a.lastModifiedTime();
            size = a.size();
        } catch (IOException ex) {
            log.warn("读取账户文件属性失败: {} - {}", p, ex.getMessage());
        }
        state = new State(p, mtime, size, true, Map.copyOf(updated));
        log.info("账户 {} 已修改密码并写回 {}", username, p);
    }

    /** 读文件树 -> 改目标账户 password 节点 -> 临时文件 + 原子 move 回写（UTF-8，pretty print）。 */
    private void writePassword(Path p, String username, String hash) {
        JsonNode root;
        try {
            root = mapper.readTree(Files.readAllBytes(p));
        } catch (IOException ex) {
            throw new ApiException(500, "读取账户文件失败: " + reason(ex));
        }
        ObjectNode target = null;
        JsonNode arr = root == null ? null : root.get("accounts");
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                if (n != null && n.isObject() && matchesAccount((ObjectNode) n, username)) {
                    target = (ObjectNode) n;
                    break;
                }
            }
        }
        if (target == null) {
            throw new ApiException(500, "账户文件中未找到账户 " + username + "，无法保存新密码");
        }
        target.put("password", hash);

        Path dir = p.toAbsolutePath().getParent();
        Path tmp = null;
        try {
            byte[] bytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
            tmp = Files.createTempFile(dir, "accounts-", ".tmp");
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignore) {
                    // 临时文件清理失败不影响错误上报
                }
            }
            throw new ApiException(500, "写入账户文件失败: " + reason(ex));
        }
    }

    /** 与加载规则一致：username（去空白）相等且 password 非空白的账户节点。 */
    private static boolean matchesAccount(ObjectNode n, String username) {
        JsonNode u = n.get("username");
        JsonNode pw = n.get("password");
        return u != null && u.isValueNode() && !u.isNull() && username.equals(u.asText().trim())
                && pw != null && pw.isValueNode() && !pw.isNull() && ConfigService.hasText(pw.asText());
    }

    private static String reason(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    // ---------- 密码哈希 ----------

    /** 生成 pbkdf2$&lt;iter&gt;$&lt;saltB64&gt;$&lt;hashB64&gt;。 */
    private String hashPassword(String password) {
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] hash = pbkdf2(password, salt, PBKDF2_ITERATIONS, HASH_BITS);
        return PBKDF2_TAG + "$" + PBKDF2_ITERATIONS + "$"
                + Base64.getEncoder().encodeToString(salt) + "$"
                + Base64.getEncoder().encodeToString(hash);
    }

    private record Pbkdf2Hash(int iterations, byte[] salt, byte[] hash) {
    }

    /** 解析 pbkdf2 哈希串；不是合法哈希形式返回 null（按明文处理）。 */
    private static Pbkdf2Hash parsePbkdf2(String stored) {
        if (!stored.startsWith(PBKDF2_TAG + "$")) {
            return null;
        }
        String[] parts = stored.split("\\$", -1);
        if (parts.length != 4 || !PBKDF2_TAG.equals(parts[0])) {
            return null;
        }
        try {
            int iter = Integer.parseInt(parts[1]);
            byte[] salt = Base64.getDecoder().decode(parts[2]);
            byte[] hash = Base64.getDecoder().decode(parts[3]);
            if (iter <= 0 || iter > PBKDF2_MAX_ITERATIONS || salt.length == 0 || hash.length == 0) {
                return null;
            }
            return new Pbkdf2Hash(iter, salt, hash);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private boolean verifyPassword(String stored, String given) {
        if (stored == null || given == null || given.isEmpty()) {
            return false;
        }
        Pbkdf2Hash h = parsePbkdf2(stored);
        if (h == null) {
            return constantTimeEquals(stored, given);
        }
        byte[] actual = pbkdf2(given, h.salt, h.iterations, h.hash.length * 8);
        return MessageDigest.isEqual(actual, h.hash);
    }

    /** 先各自 SHA-256 再常量时间比较，消除长度差异。 */
    private static boolean constantTimeEquals(String a, String b) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] da = md.digest(a.getBytes(StandardCharsets.UTF_8));
            byte[] db = md.digest(b.getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(da, db);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static byte[] pbkdf2(String password, byte[] salt, int iterations, int bits) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, bits);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2 计算失败: " + e.getMessage(), e);
        } finally {
            spec.clearPassword();
        }
    }
}
