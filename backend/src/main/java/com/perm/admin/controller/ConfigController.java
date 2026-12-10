package com.perm.admin.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.perm.admin.auth.AccountService;
import com.perm.admin.config.ConfigService;
import com.perm.admin.config.DataSourceManager;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/config")
public class ConfigController {

    private final ConfigService configService;
    private final DataSourceManager dataSourceManager;
    private final AccountService accountService;

    public ConfigController(ConfigService configService, DataSourceManager dataSourceManager,
                            AccountService accountService) {
        this.configService = configService;
        this.dataSourceManager = dataSourceManager;
        this.accountService = accountService;
    }

    /** 配置树（密码已脱敏为 ***）。鉴权开启时仅管理员可访问（拦截器控制）。 */
    @GetMapping
    public JsonNode get() {
        return configService.maskedConfig();
    }

    /** 公开元数据树：去掉连接串/字段映射等敏感与内部字段，供前端下拉/级联使用。 */
    @GetMapping("/meta")
    public JsonNode meta() {
        return configService.metaConfig();
    }

    /** 从磁盘重读配置（含账户文件），并重建数据源缓存；返回新的脱敏配置树。 */
    @PostMapping("/reload")
    public JsonNode reload() {
        configService.load();
        accountService.reload();
        dataSourceManager.rebuild();
        return configService.maskedConfig();
    }
}
