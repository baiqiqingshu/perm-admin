package com.perm.admin.auth;

import com.perm.admin.config.ConfigModel.EnvNode;
import com.perm.admin.config.ConfigModel.Option;
import com.perm.admin.config.ConfigModel.Project;
import com.perm.admin.config.ConfigService.ResolvedTable;

import java.util.List;

/**
 * 已登录的编辑账户视图（不含密码）。
 * projects / environments / scopes 为空表示该维度不限制。
 */
public record AuthUser(String username, boolean admin, List<String> projects,
                       List<String> environments, List<String> scopes) {

    public AuthUser {
        projects = projects == null ? List.of() : List.copyOf(projects);
        environments = environments == null ? List.of() : List.copyOf(environments);
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
    }

    /** 项目 code 或 name 命中账户的项目列表（列表为空 = 不限制）。 */
    public boolean canEditProject(Project p) {
        return projects.isEmpty() || (p != null && containsAny(projects, p.code, p.name));
    }

    /** 环境 code 或 name 命中账户的环境列表（列表为空 = 不限制）。 */
    public boolean canEditEnvironment(EnvNode e) {
        return environments.isEmpty() || (e != null && containsAny(environments, e.code, e.name));
    }

    /** 项目与环境均可编辑。 */
    public boolean canEditTable(ResolvedTable rt) {
        return canEditProject(rt.project()) && canEditEnvironment(rt.environment());
    }

    /** 数据范围选项的 label 或 value 命中账户的范围列表（列表为空 = 不限制）。 */
    public boolean canEditScope(Option o) {
        return scopes.isEmpty() || (o != null && containsAny(scopes, o.label, o.value));
    }

    /** 给定字符串（可为 label 或 value）命中账户的范围列表（列表为空 = 不限制）。 */
    public boolean canEditScope(String labelOrValue) {
        return scopes.isEmpty() || (labelOrValue != null && scopes.contains(labelOrValue));
    }

    private static boolean containsAny(List<String> list, String a, String b) {
        return (a != null && list.contains(a)) || (b != null && list.contains(b));
    }
}
