package com.perm.admin.auth;

import com.perm.admin.common.ApiException;
import com.perm.admin.config.ConfigModel.Option;
import com.perm.admin.config.ConfigService.ResolvedTable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 编辑权限校验收集器：逐项检查 项目/环境/数据范围，收集全部违规后一次性以 403 拒绝（严格模式，不静默过滤）。
 * user 为 null 表示鉴权关闭，所有检查均为空操作。
 */
public final class EditGuard {

    private static final int MAX_LISTED = 5;

    private final AuthUser user;
    private final Set<String> projects = new LinkedHashSet<>();
    private final Set<String> environments = new LinkedHashSet<>();
    private final Set<String> scopes = new LinkedHashSet<>();

    public EditGuard(AuthUser user) {
        this.user = user;
    }

    public boolean enabled() {
        return user != null;
    }

    /** 检查目标表所属 项目 与 环境。 */
    public void checkTable(ResolvedTable rt) {
        if (user == null) {
            return;
        }
        if (!user.canEditProject(rt.project())) {
            projects.add(nameOf(rt.project().name, rt.project().code));
        }
        if (!user.canEditEnvironment(rt.environment())) {
            environments.add(nameOf(rt.environment().name, rt.environment().code));
        }
    }

    /**
     * 检查某个数据范围。value 为实际存储值；display 为请求里给的 label（或裸 value），可为 null。
     * 账户 scopes 元素匹配 label 或 value；表内按 value 反查到的选项 label 也参与匹配。
     */
    public void checkScope(List<Option> tableScopes, String value, String display) {
        if (user == null || user.scopes().isEmpty()) {
            return;
        }
        if (user.canEditScope(value)) {
            return;
        }
        if (display != null && user.canEditScope(display)) {
            return;
        }
        String label = null;
        if (tableScopes != null) {
            for (Option o : tableScopes) {
                if (o != null && Objects.equals(o.value, value)) {
                    if (user.canEditScope(o)) {
                        return;
                    }
                    if (label == null) {
                        label = o.label;
                    }
                }
            }
        }
        String name;
        if (display != null && !display.equals(value)) {
            name = display;
        } else if (label != null) {
            name = label;
        } else {
            name = value != null ? value : "(空)";
        }
        scopes.add(name);
    }

    /** 存在任一违规则抛 403。 */
    public void assertAllowed() {
        if (projects.isEmpty() && environments.isEmpty() && scopes.isEmpty()) {
            return;
        }
        List<String> parts = new ArrayList<>();
        if (!projects.isEmpty()) {
            parts.add("项目[" + join(projects) + "]");
        }
        if (!environments.isEmpty()) {
            parts.add("环境[" + join(environments) + "]");
        }
        if (!scopes.isEmpty()) {
            parts.add("数据范围[" + join(scopes) + "]");
        }
        throw new ApiException(403, "无权编辑: " + String.join("；", parts));
    }

    private static String join(Set<String> items) {
        List<String> list = new ArrayList<>(items);
        if (list.size() > MAX_LISTED) {
            return String.join("、", list.subList(0, MAX_LISTED)) + "等";
        }
        return String.join("、", list);
    }

    private static String nameOf(String name, String code) {
        if (name != null && !name.isBlank()) {
            return name;
        }
        return code != null ? code : "(空)";
    }
}
