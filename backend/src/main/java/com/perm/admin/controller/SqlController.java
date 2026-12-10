package com.perm.admin.controller;

import com.perm.admin.auth.AccountService;
import com.perm.admin.auth.AuthContext;
import com.perm.admin.auth.AuthUser;
import com.perm.admin.common.ApiException;
import com.perm.admin.service.PermissionService;
import com.perm.admin.service.PermissionService.ExecRequest;
import com.perm.admin.service.PermissionService.PreviewRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/sql")
public class SqlController {

    private final PermissionService permissionService;
    private final AccountService accountService;

    public SqlController(PermissionService permissionService, AccountService accountService) {
        this.permissionService = permissionService;
        this.accountService = accountService;
    }

    /** 生成待执行 SQL 计划（insert/delete），按 数据源+表 分组。鉴权开启时需登录并按账户范围校验、签发语句 sig。 */
    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestBody PreviewRequest req, HttpServletRequest request) {
        return permissionService.preview(req, currentUser(request));
    }

    /** 执行 SQL 计划：每组一个事务，失败回滚该组、继续其余组。鉴权开启时每条语句必须带有效 sig。 */
    @PostMapping("/execute")
    public Map<String, Object> execute(@RequestBody ExecRequest req, HttpServletRequest request) {
        return permissionService.execute(req, currentUser(request));
    }

    /**
     * 当前登录账户；鉴权关闭返回 null（旧行为）。鉴权开启却无登录用户时再次拒绝（拦截器之外的纵深防御）。
     */
    private AuthUser currentUser(HttpServletRequest request) {
        AuthUser user = AuthContext.user(request);
        if (user == null && accountService.enabled()) {
            throw new ApiException(401, "请先登录");
        }
        return user;
    }
}
