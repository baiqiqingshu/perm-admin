# iter6：编辑账户（登录鉴权 + 按项目/环境/数据范围限制编辑）

## 目标

1. 本地可选提供一个独立的**编辑账户配置文件** `accounts.json`；默认不存在，不存在则行为与 v1.0.6 完全一致（无登录、全部可操作）。
2. 账户可配置：账户名、密码、可编辑的 项目 / 环境 / 数据范围（缺省 = 不限制）、是否管理员。
3. 文件存在且至少配置了一个账户时，鉴权开启：
   - **删除/新增权限（sql preview + execute）必须登录**；
   - 未登录只能**查询**，且**不能查看配置、不能重新加载配置**；
   - 已登录的普通账户同样默认**不能查看配置/重载配置**，需配置 `"admin": true`；
   - 编辑能力 = 删除某用户的权限、新增用户权限；受账户的 项目/环境/数据范围 限制。
4. 登录用户可修改**本账户密码**，修改后直接回写本地 `accounts.json`。

## 账户配置文件 `accounts.json`

```json
{
  "accounts": [
    { "username": "admin", "password": "admin123", "admin": true },
    { "username": "zhangsan", "password": "pw1",
      "projects": ["erp"], "environments": ["dev", "test"], "scopes": ["本部门", "仅本人"] },
    { "username": "lisi", "password": "pw2" }
  ]
}
```

| 字段 | 说明 |
|---|---|
| `username` | 必填，唯一（区分大小写）；重复取第一个并 warn |
| `password` | 必填。明文，或 `pbkdf2$<iter>$<saltB64>$<hashB64>`（修改密码后程序写入的哈希形式）。手改成明文即可重置 |
| `admin` | 可选，默认 false。true 才能 查看配置（`GET /api/config`）与 重新加载配置（`POST /api/config/reload`）。与编辑范围正交 |
| `projects` | 可选。可编辑的项目，元素匹配项目 `code` 或 `name`；缺省/空数组 = 所有项目 |
| `environments` | 可选。可编辑的环境，元素匹配环境 `code` 或 `name`；缺省/空 = 所有环境 |
| `scopes` | 可选。可编辑的数据范围，元素匹配范围选项的 `label` 或 `value`；缺省/空 = 所有范围 |

- 仅配置账户密码 = 可编辑所有项目/环境/范围。三个维度同时配置为 AND 关系。
- **启用条件**：找到账户文件，且至少 1 个有效账户（有 username 和 password）。文件存在但数组为空 → 不启用。
- **失败关闭**：启动时文件存在但 JSON 损坏 → 视为"启用但无任何有效账户"（所有人只读，admin 功能不可用），日志 error；运行中热加载遇到损坏 JSON → 保留上一份有效账户并 warn。运行中文件被删除 → 保留上一份有效账户，直到重启或 reload。
- 账户文件**热加载**：每次鉴权相关请求比较文件 mtime，变化则重载；`POST /api/config/reload` 会重新解析路径并强制重载。

### 路径解析（与 permissions.json 并列，先命中先用）

1. 环境变量 `PERM_ACCOUNTS`
2. 属性 `perm.accounts`（`--perm.accounts=`）
3. 已解析到的 permissions.json 同目录下的 `accounts.json`
4. `./accounts.json` > `./config/accounts.json` > `../config/accounts.json`
5. `jpackage.app-path`（exe）所在目录的 `accounts.json`

显式指定（1/2）即使文件不存在也视为"无账户文件"（不启用，不报错）。未找到 = 不启用。

> 打包注意：`accounts.json` 必须像 `permissions.json` 一样被排除出 EVB/7z 单 exe 包（虚拟副本会遮蔽用户外置文件）。发布物只附带 `accounts.example.json` 模板，**不**附带 `accounts.json`。

## 后端设计

### 包与类（`com.perm.admin.auth`，不用 Lombok）

- `AccountModel`：文件 POJO（`accounts` 列表 → `Account{username,password,admin,projects,environments,scopes}`）。
- `AccountService`：路径解析 / 加载 / mtime 热加载 / `enabled()` / 校验密码（明文 + pbkdf2，常量时间比较）/ `changePassword(username, old, new)`（用 Jackson tree 只改目标账户的 `password` 节点，其余字段原样保留，pretty print，临时文件 + 原子 move 回写；写失败抛 500 带原因）。PBKDF2WithHmacSHA256，迭代 120000，盐 16 字节。
- `AuthUser`（record）：`username, admin, projects, environments, scopes` + `canEditTable(ResolvedTable)`、`canEditScope(Option)`/`canEditScope(String value)`。
- `SessionService`：内存 token → username，`SecureRandom` 32 字节 base64url；闲置 12 小时过期（滑动续期）；`logout`；改密码后废弃该用户**其它**会话。
- `StatementSigner`：启动时随机 32 字节密钥；`sign(user, dbCode, prepared, params)` = `<签发 epoch 秒>.<base64url(HMAC-SHA256)>`，规范串含 username、用户**权限摘要**（admin + 排序后的 projects/environments/scopes）、时间戳、dbCode、prepared、params（各字段带长度前缀，null 参数用独立标记）；`verify` 常量时间比较，先验 HMAC 再判过期（TTL 60 分钟）。用户权限变化或超时后旧 sig 全部失效。
- `AuthInterceptor`（HandlerInterceptor，注册到 `/api/**`，OPTIONS 放行）：解析 `Authorization: Bearer <token>` → 把 `AuthUser`（或 null）放入 request attribute（`AuthContext.USER`）。鉴权关闭时全部放行。开启时规则（**默认拒绝**）：

| 路径 | 要求 |
|---|---|
| `/api/auth/**` | 放行（`password` 在控制器内要求登录） |
| `GET /api/config/meta` | 放行 |
| `POST /api/permissions/query` | 放行 |
| `GET /api/config`、`POST /api/config/reload` | 管理员（未登录 401 / 非管理员 403 `需要管理员账户`） |
| `/api/sql/**` | 登录（未登录 401 `请先登录`） |
| 其它 `/api/**` | 登录 |

- `AuthController`（`/api/auth`）：`status` / `login` / `logout` / `password`。

### 接口契约

`GET /api/auth/status`（始终 200，可带可不带 token）
```json
{"enabled":true,"loggedIn":true,
 "user":{"username":"zhangsan","admin":false,"projects":["erp"],"environments":["dev","test"],"scopes":["本部门"]}}
```
未启用：`{"enabled":false,"loggedIn":false,"user":null}`；启用但未登录/token 失效：`{"enabled":true,"loggedIn":false,"user":null}`。`projects/environments/scopes` 永远是数组（空 = 不限制）。

`POST /api/auth/login` body `{"username","password"}` → 200 `{"token":"...","user":{...同上}}`；账号或密码错 401 `{"error":"用户名或密码错误"}`（不区分哪个错）；未启用 400 `{"error":"未启用账户登录"}`。

`POST /api/auth/logout` → 200 `{"ok":true}`（无/坏 token 也 200）。

`POST /api/auth/password` body `{"oldPassword","newPassword"}`，需登录 → 200 `{"ok":true}`。旧密码错 400 `原密码错误`；新密码长度 < 6 或 > 64、或与旧密码相同 400；写文件成功后立即生效（内存账户同步更新，mtime 记录更新，避免被自己的写入触发重复重载）。

`GET /api/config/meta`（新增，**公开**）：与 `GET /api/config` 同树，但去掉敏感/内部字段：数据库节点只保留 `code,name,permissionTables`；权限表只保留 `code,name,tableName,scopes,permissions`。前端下拉/级联用它。`GET /api/config` 保持原行为（脱敏全树），仅在鉴权开启时变为管理员专属。

### 编辑权限校验（PermissionService）

`preview(req, user)` / `execute(req, user)`：`user == null` 表示鉴权关闭 → 不做任何校验、行为与旧版完全一致。

- **delete 预览**：每个 item 解析到权限表后检查 项目/环境 可编辑，并按该表 `scopes` 把 `scopeValue` 反查 label，检查数据范围可编辑（`scopes` 元素匹配 label 或 value；表内查不到该 value 时只按原始 value 匹配）。
- **insert 预览**（targets 模式与 rows 模式）：每个命中的目标表检查 项目/环境；每个解析出的 范围选项（label 翻译后的 `Sel`）检查数据范围。
- **严格拒绝**：任一违规 → 整个预览 `403`，`{"error":"无权编辑: 项目[演示项目]；环境[生产环境]；数据范围[全部数据]"}`（项目/环境显示 name；去重，每个维度最多列 5 项，超出加 `等`）。不静默过滤。
- **execute**：鉴权开启时每条语句必须带预览返回的 `sig` 且校验通过，否则整个请求 `403 {"error":"语句未经预览授权，请重新预览后执行"}`；sig 合法但超过 60 分钟 → `403 {"error":"预览已过期，请重新预览后执行"}`。因此登录用户无法执行任意 SQL，也无法绕过 preview 的范围校验。`sig` 绑定 username + 权限摘要 + dbCode + prepared + params，不能跨用户复用，权限被改动后需重新预览。
- **preview 响应**：鉴权开启时 `groups[].statements[]` 增加 `sig` 字段（关闭时不输出，保持旧响应结构）。前端把 preview 的 groups 原样回传 execute 即可（现有实现已是原样透传）。

### 其它后端改动

- `ConfigController.reload`：额外调用 `accountService.reload()`。
- `ConfigController` 新增 `GET /meta`（`ConfigService.metaConfig()`）。
- `WebConfig` 注册拦截器；CORS `allowedHeaders("*")` 已覆盖 `Authorization`。
- `GlobalExceptionHandler` 无需改（`ApiException(401/403, msg)` 已转 `{error}`）。
- `pom.xml` 版本 → `1.0.7`。

## 前端设计

- `store/auth.js`：`authState` reactive `{enabled, loggedIn, loaded, user:{username,admin,projects,environments,scopes}|null}`；token 存 `localStorage['perm-admin-token']`；`loadAuth()`（`/auth/status`）、`login()`、`logout()`、`changePassword()`；
  - `canEditConfig()`（查看/重载配置）= `!enabled || (loggedIn && user.admin)`；
  - `requireLogin()`：`!enabled || loggedIn` 直接返回 true，否则弹登录框，登录成功 resolve true，取消 resolve false；
  - `canEditRow(row)` / `canEditScopeLabel` 等：按 `user.projects/environments/scopes` 对 code 或 name、label 或 value 判定（空 = 不限）。
- `api/request.js`：请求拦截器加 `Authorization: Bearer <token>`；响应 401 且非 `/auth/login`：清 token、`authState.loggedIn=false`，并提示"登录已过期，请重新登录"（可被 `silentError` 抑制）。
- `api/index.js`：新增 `getAuthStatus/login/logout/changePassword/getConfigMeta`；`getConfig`（全树）仅 ConfigDrawer 使用。
- `store/config.js`：`loadConfig` 改走 `/config/meta`（匿名可用）。`ConfigDrawer` 打开时单独拉 `/config` 全树展示，不再复用 `configState`。
- `components/LoginDialog.vue`、`components/PasswordDialog.vue`；`App.vue` 顶栏右侧：鉴权开启时显示账号入口（未登录"登录"按钮；已登录 el-dropdown：用户名 + 管理员标签 / 修改密码 / 退出登录）。
- `App.vue`：「重新加载配置」图标按钮与「查看配置」按钮仅 `canEditConfig()` 时显示；图标按钮改为真正 `POST /config/reload` 后刷新 meta。登录/退出后重新评估。
- 写操作入口门禁：`PermissionQuery`（行删除、批量删除）与 `PermissionAdd`（新增预览）在调用 `previewSql` 前 `await requireLogin()`，取消则中止；preview/execute 返回 401 弹登录框。`403 无权编辑` 作为错误 toast 显示（沿用拦截器 `ElMessage.error`）。
- 体验细节：已登录但受限账户 → 查询表格中不可编辑行的「删除」按钮置灰（tooltip"无权编辑此行"），批量删除遇不可编辑行提示后中止；新增页数据范围选项中不可编辑项置灰（全选跳过禁用项），目标级联某级为空且账户在该级有限制时，提交前把空展开为"账户可编辑的 code 列表"（后端严格校验，前端负责让"空=全部"表现为"全部我可编辑的"）。
- 未登录/未启用时 UI 与旧版无差异（鉴权关闭）。

## 发布物 / 文档

- `config/accounts.example.json` 模板；`build-exe.ps1`：README 增加账户说明、复制 `accounts.example.json` 进 zip/release/app-image、EVB 与 7z 包排除 `accounts.json`。
- `docs/design.md`：新增账户/鉴权章节、API 表、版本号；`AGENTS.md`、`perm-config` skill（reload 在鉴权开启时需管理员 token）同步。
- 版本 `1.0.7`；GitHub Release `v1.0.7`（附 zip / exe / permissions.json / accounts.example.json）。

## 实现补充（联调后确认）

- 启动时账户文件损坏 → 启用但无有效账户；之后文件被修好，下一次任意 `/api/**` 请求会按 mtime 自动热加载恢复，无需 reload。
- 运行中把文件改成 `{"accounts":[]}` 或所有账户缺 username/password → 视为"未配置账户"，**鉴权关闭**（符合启用条件；编辑文件时请注意）。
- 拦截器判定用 `getServletPath()` 归一化路径，`/api//config`、`/api/auth/../config`、`;a=b` 等变体同样按真实路径鉴权。
- 手工修改账户文件中某用户的 项目/环境/范围：已登录会话立即按新权限生效（每次请求读最新账户）；账户被删除则会话失效；手改密码不使会话失效，仅 API 改密会废弃该用户其它会话。
- `projects/environments/scopes` 允许写成单个字符串（按单元素数组处理）；用户名去首尾空白；文件允许 BOM；`password` 不是合法 pbkdf2 形式时按明文处理。
- 界面改密后 `accounts.json` 以 Jackson pretty print 重写（缩进/换行风格可能与手写不同，内容与其它字段原样保留）。

## 已知限制（原型）

- sig 在 TTL 内可重放（同一份 insert 提交两次会产生重复行）；前端确认按钮执行期间禁用，未做服务端一次性 nonce。
- 会话在内存，重启失效；无登录失败限流。
- 明文密码为人工编辑的便利形式；通过界面改密后落盘为 PBKDF2 哈希。
- 仅保护本工具的 API；不限制直连数据库。
