package com.perm.admin.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * 编辑账户配置模型，对应 accounts.json（与 permissions.json 并列的独立文件）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class AccountModel {

    public List<Account> accounts = List.of();

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Account {
        public String username;
        /** 明文，或 pbkdf2$&lt;iter&gt;$&lt;saltB64&gt;$&lt;hashB64&gt; */
        public String password;
        public Boolean admin;
        /** 可编辑的项目（code 或 name），空/缺省 = 不限制 */
        public List<String> projects;
        /** 可编辑的环境（code 或 name），空/缺省 = 不限制 */
        public List<String> environments;
        /** 可编辑的数据范围（label 或 value），空/缺省 = 不限制 */
        public List<String> scopes;
    }
}
