# perm-admin 实施文档

本地权限管理工具：通过一份 JSON 配置接入多个项目的权限表，支持跨库查询用户权限、批量删除、批量新增，所有写操作先预览 SQL（按数据源+表分组）再确认执行。

## 目录结构

```
perm-admin/
  backend/            # Spring Boot 3.5 + JdbcTemplate 动态多数据源
  frontend/           # Vite + Vue3 + Element Plus
  config/permissions.json   # 权限配置（唯一事实来源）
  config/accounts.example.json   # 编辑账户模板（可选；复制为 accounts.json 即启用登录鉴权）
  config/accounts.json      # （可选，用户自建，含密码勿入库）编辑账户；不存在则不启用鉴权
  docs/
```

## 配置 JSON Schema（config/permissions.json）

```json
{
  "projects": [
    {
      "code": "demo",
      "name": "演示项目",
      "environments": [
        {
          "code": "dev",
          "name": "开发环境",
          "databases": [
            {
              "code": "demo-db",
              "name": "演示库",
              "jdbcUrl": "jdbc:h2:file:./data/demo",
              "username": "sa",
              "password": "",
              "driverClassName": "org.h2.Driver",       // 可选，默认按 jdbcUrl 自动识别
              "autoInit": true,                          // 可选：启动时建表+灌演示数据（仅本地demo用）
              "permissionTables": [
                {
                  "code": "user_perm",
                  "name": "用户权限表",
                  "tableName": "t_user_permission",
                  "fields": {
                    "personId":   "user_no",      // 人员字段（工号）
                    "personName": "user_name",    // 人员名称字段（可空）
                    "scope":      "data_scope",   // 数据访问范围字段
                    "permission": "perm_type"     // 权限字段
                  },
                  "otherFields": {                     // 插入时其余字段填充
                    "create_by": "perm-tool",
                    "create_time": "${now}",
                    "remark": "${personId}"            // 支持占位符 ${personId} ${personName} ${now}
                  },
                  "scopes": [                          // 数据访问范围可选值：存储值+显示名
                    {"value": "ALL",  "label": "全部数据"},
                    {"value": "DEPT", "label": "本部门"}
                  ],
                  "permissions": [                     // 权限字段可选值：存储值+显示名
                    {"value": "R", "label": "查询"},
                    {"value": "W", "label": "编辑"}
                  ]
                }
              ]
            }
          ]
        }
      ]
    }
  ]
}
```

说明：
- 项目→环境→数据库→权限表四级树。一般一个环境一个库，但配置允许数组。
- `permissions`/`scopes` 的 `label` 是跨表统一的显示名；同一 label 在不同表可对应不同 `value`，列表筛选按 label 进行（后端把每个 label 翻译成各表实际 value 过滤；多选为 OR，某表不支持的 label 忽略，全部不支持则跳过该表）。
- 密码不出现在 GET /api/config 响应中（返回 `***`）。

## 后端 API（端口 18917）

| 方法 | 路径 | 说明 | 鉴权开启时 |
|---|---|---|---|
| GET | /api/config/meta | 精简配置树（仅 code/name/表名/范围/权限选项，前端下拉级联用） | 公开 |
| GET | /api/config | 配置树（密码掩码） | 管理员 |
| POST | /api/config/reload | 从磁盘重载配置（同时重载账户文件） | 管理员 |
| POST | /api/permissions/query | 查询权限列表 | 公开 |
| POST | /api/sql/preview | 生成待执行 SQL 计划（insert/delete） | 登录 + 编辑范围校验 |
| POST | /api/sql/execute | 执行 SQL 计划（每组一事务） | 登录 + 语句签名校验 |
| GET | /api/auth/status | 鉴权是否开启 / 当前登录态 | 公开 |
| POST | /api/auth/login | 登录，返回 token | 公开 |
| POST | /api/auth/logout | 退出登录 | 公开 |
| POST | /api/auth/password | 修改当前账户密码（回写 accounts.json） | 登录 |

鉴权矩阵（账户文件存在且至少 1 个有效账户时开启，详见「编辑账户与鉴权」；**默认拒绝**：上表未列出的其它 `/api/**` 一律要求登录；鉴权关闭时全部放行，行为同 v1.0.6）：未登录可 `query` 与 `config/meta`；删除/新增（preview + execute）需登录；`GET /api/config` 与 `POST /api/config/reload` 需管理员（未登录 401，非管理员 403 `需要管理员账户`）。

### POST /api/permissions/query
请求（多选契约）：
```json
{"projects":["demo"],"environments":["dev"],"databases":["demo-db"],"tableCodes":["user_perm"],
 "permissionLabels":["查询","编辑"],"scopeLabels":["全部数据"],"keyword":"zhang"}
```
所有字段可选；`projects/environments/databases/tableCodes/permissionLabels/scopeLabels` 均为数组，空数组或缺省表示不过滤。仍兼容旧单值字段：`project/environment/database/tableCode/permissionLabel/scopeLabel`；同一级旧字段存在时优先。权限/范围多选为 OR 语义，后端逐表把 label 翻译为实际 value 后用 `IN` 查询，某表不支持的 label 忽略，全部不支持则跳过该表。返回打平的行列表（跨表/跨库合并，不限行数；大结果集由前端虚拟滚动表格渲染）：
```json
{"rows":[{
  "project":"demo","projectName":"演示项目","environment":"dev","environmentName":"开发环境",
  "database":"demo-db","databaseName":"演示库","tableCode":"user_perm","tableName":"t_user_permission",
  "personId":"u001","personName":"张三",
  "scopeValue":"ALL","scopeLabel":"全部数据",
  "permissionValue":"R","permissionLabel":"查询"
}]}
```
- `keyword` 对工号、姓名做 LIKE。
- 行唯一性约定：一个用户 × 一个数据范围 × 一个权限 = 一条记录。

### POST /api/sql/preview
删除（行来自 query 结果回传）：
```json
{"type":"delete","items":[{"project":"demo","environment":"dev","database":"demo-db",
  "tableCode":"user_perm","personId":"u001","personName":"张三",
  "scopeValue":"ALL","permissionValue":"R"}]}
```
新增（笛卡尔积：人员 × 权限 × 范围）：
```json
{"type":"insert","project":"demo","environment":"dev","database":"demo-db","tableCode":"user_perm",
 "persons":[{"id":"u009","name":"王五"}],
 "permissions":["R","W"],"scopes":["ALL"]}
```
统一响应（按 数据源+表 分组）：
```json
{"groups":[{
  "key":"demo-db|t_user_permission",
  "dbCode":"demo-db","dbName":"演示库","jdbcUrl":"jdbc:h2:file:./data/demo",
  "tableName":"t_user_permission",
  "statements":[{"sql":"DELETE FROM t_user_permission WHERE user_no='u001' AND data_scope='ALL' AND perm_type='R' AND user_name='张三'",
                 "prepared":"DELETE FROM t_user_permission WHERE user_no=? AND data_scope=? AND perm_type=? AND user_name=?",
                 "params":["u001","ALL","R","张三"]}]
}]}
```
- `sql` 仅用于页面展示（字面量已转义）；执行用 `prepared`+`params`。
- 鉴权开启时每条 statement 额外带 `sig`（执行授权签名，见「编辑账户与鉴权」）；鉴权关闭时不输出该字段，响应结构同旧版。
- delete 条件：personId + scope + permission + personName（null 时生成 `col IS NULL`）。
- insert 列：映射字段 + otherFields；不带 id。

### POST /api/sql/execute
请求体 = preview 响应的 `{groups:[...]}`。每个 group 一个事务，失败回滚该组、继续其余组：
```json
{"results":[{"key":"demo-db|t_user_permission","success":true,"rows":3,"error":null}]}
```
鉴权开启时，前端把 preview 的 groups 原样回传即可（含 `sig`）；任一语句缺 `sig` 或校验失败整个请求 `403 {"error":"语句未经预览授权，请重新预览后执行"}`。

### GET /api/config/meta
公开。与 `GET /api/config` 同树，但去掉敏感/内部字段：数据库节点只保留 `code,name,permissionTables`（无 jdbcUrl/账号），权限表只保留 `code,name,tableName,scopes,permissions`。前端下拉/级联、新增页都用它，因此未登录也能正常查询；`GET /api/config`（全树，密码仍为 `***`）仅「查看配置」抽屉使用。

### /api/auth/*
`GET /api/auth/status`（始终 200，可带可不带 `Authorization: Bearer <token>`）：
```json
{"enabled":true,"loggedIn":true,
 "user":{"username":"zhangsan","admin":false,"projects":["erp"],"environments":["dev","test"],"scopes":["本部门"]}}
```
未启用 `{"enabled":false,"loggedIn":false,"user":null}`；启用但未登录/token 失效 `{"enabled":true,"loggedIn":false,"user":null}`；`projects/environments/scopes` 永远是数组（空 = 不限制）。

- `POST /api/auth/login` body `{"username","password"}` → 200 `{"token":"...","user":{...同上}}`；账号或密码错 401 `用户名或密码错误`（不区分哪个错）；未启用 400 `未启用账户登录`。
- `POST /api/auth/logout` → 200 `{"ok":true}`（无/坏 token 也 200）。
- `POST /api/auth/password` body `{"oldPassword","newPassword"}`，需登录 → 200 `{"ok":true}`；旧密码错 400 `原密码错误`；新密码长度 < 6 或 > 64、或与旧密码相同 400。
- 错误统一为 `{"error":"..."}`：401 未登录/会话失效（`请先登录`），403 无权限（管理员专属、无权编辑、签名无效）。

## 前端页面（vite dev 5173，/api 代理到 18917）

单页 + 两个 tab：

1. **权限查询**
   - 筛选栏：项目/环境/数据库/权限表（四级均多选、可搜索，上级为空表示全部且下级选项随上级收敛）、权限显示名/数据范围显示名（多选）、关键字。
   - 表格列：勾选框、序号、工号、用户名称、项目、环境、数据库、权限表、数据范围(显示名+值)、权限(显示名+值)、操作(删除)。
   - 结果表为 `el-table-v2` 虚拟滚动（只渲染可视区行，大结果集不卡顿），勾选/序号列固定左侧、操作列固定右侧；列宽按内容预设并自动填满宽屏，表头右缘可拖动调整（双击恢复）；表格高度按视口动态计算，始终延伸到页面底部（最小 320px，不产生页面外层滚动条）。
   - 表头提供排序/筛选按钮：排序加入上方排序键，可切换方向、前移/后移、删除；筛选基于当前查询结果去重生成，支持搜索、勾选/取消、多选、全选当前搜索、清空。
   - 批量勾选/取消 → 批量删除；行内删除 → 同样走预览。
   - 删除 → SQL 预览弹窗（按数据源+表分栏 el-tabs/collapse 展示 SQL 列表）→ 确定执行 → 结果提示 → 刷新。
2. **新增权限**
   - 批量人员输入：文本域每行 `工号` 或 `工号,姓名`。
   - 目标范围四级均多选；勾选权限（显示名）+ 数据范围（显示名），均为多选。
   - 各多选下拉头部提供全选（跳过禁用项）/清空/已选计数，便于选项较多时快速添加。
   - 确定 → 同一预览弹窗 → 执行。
3. 顶部小入口：查看当前配置树（抽屉只读展示）、重新加载配置。
4. 账号入口（仅鉴权开启时显示）：顶栏右侧「登录」按钮；登录后为用户菜单（用户名 + 管理员标签 / 修改密码 / 退出登录）。未登录点击删除/新增预览会弹出登录框；受限账户在查询表中不可编辑行的「删除」置灰，新增页不可编辑的数据范围选项置灰；「查看配置」「重新加载配置」仅管理员可见。鉴权关闭时 UI 与旧版无差异。

## 编辑账户与鉴权（可选，v1.0.7）

默认不存在账户文件，行为与 v1.0.6 完全一致（无登录、全部可操作）。提供 `accounts.json` 后开启鉴权：**未登录只能查询**；删除/新增（编辑）必须登录，且受账户的 项目/环境/数据范围 限制；查看配置、重新加载配置需管理员账户。完整设计见 iter6-edit-accounts.md。

### 账户文件 accounts.json

```json
{
  "accounts": [
    { "username": "admin", "password": "admin123", "admin": true },
    { "username": "zhangsan", "password": "zhangsan123",
      "projects": ["erp"], "environments": ["dev", "test"], "scopes": ["本部门", "仅本人"] },
    { "username": "lisi", "password": "lisi123456" }
  ]
}
```

| 字段 | 说明 |
|---|---|
| `username` | 必填，唯一（区分大小写）；重复取第一个并 warn |
| `password` | 必填。明文，或 `pbkdf2$<iter>$<saltB64>$<hashB64>`（界面改密后程序写入的哈希形式）。手改成明文即可重置 |
| `admin` | 可选，默认 false。true 才能查看配置、重新加载配置；与编辑范围正交（管理员也受下面的编辑范围限制） |
| `projects` | 可选。可编辑的项目，元素匹配项目 `code` 或 `name`；缺省/空数组 = 所有项目 |
| `environments` | 可选。可编辑的环境，元素匹配环境 `code` 或 `name`；缺省/空 = 所有环境 |
| `scopes` | 可选。可编辑的数据范围，元素匹配范围选项的 `label` 或 `value`；缺省/空 = 所有范围 |

- 仅配置账户名+密码 = 可编辑所有项目/环境/范围；三个维度同时配置为 AND 关系。
- 模板见 `config/accounts.example.json`（JSON 不支持注释，字段含义以本节为准）；发布包附带该模板，但**不**附带 `accounts.json`。

### 路径解析（与 permissions.json 并列，先命中先用）

1. 环境变量 `PERM_ACCOUNTS`
2. 属性 `perm.accounts`（`-D` / `--perm.accounts=`）
3. 已解析到的 permissions.json 同目录下的 `accounts.json`
4. `./accounts.json` > `./config/accounts.json` > `../config/accounts.json`（相对工作目录）
5. `jpackage.app-path`（exe）所在目录的 `accounts.json`

显式指定（1/2）即使文件不存在也视为"无账户文件"（不启用、不报错）；全部未命中 = 不启用。

### 启用条件与失败关闭

- **启用条件**：找到账户文件，且至少 1 个有效账户（有 username 和 password）；文件存在但 `accounts` 为空 → 不启用。
- **失败关闭**：启动时文件存在但 JSON 损坏 → 视为"启用但无任何有效账户"（所有人只读，管理员功能不可用），日志 error；运行中热加载遇到损坏 JSON → 保留上一份有效账户并 warn；运行中文件被删除 → 保留上一份有效账户，直到重启或 reload。
- **热加载**：每次鉴权相关请求比较文件 mtime，变化则重载；`POST /api/config/reload` 会重新解析路径并强制重载（因此鉴权开启时 reload 需管理员 token）。删除 `accounts.json` 并重启即关闭鉴权。

### 管理员与编辑范围语义

- 「编辑」= 删除某用户的权限、为用户新增权限；「查询」不受账户限制，任何人（含未登录）可用。
- `admin` 仅控制配置的查看/重载，**不**自动放开编辑范围；需要无限制编辑的管理员，不要配置 `projects/environments/scopes`。
- 范围限制严格拒绝，不静默过滤：delete 预览逐条检查所在 项目/环境，并按该表 `scopes` 把 `scopeValue` 反查 label 检查数据范围（表内查不到该 value 时只按原始 value 匹配）；insert 预览（targets 与 rows 两种模式）对每个命中的目标表检查 项目/环境，对每个解析出的范围选项检查数据范围。任一违规整个预览 `403`：`{"error":"无权编辑: 项目[演示项目]；环境[生产环境]；数据范围[全部数据]"}`（项目/环境显示 name；去重，每个维度最多列 5 项，超出加 `等`）。

### 编辑权限校验与 sig

- 鉴权开启时 `POST /api/sql/execute` 不信任客户端传来的 SQL：每条语句必须带 preview 返回的 `sig`，且校验通过，否则整个请求 `403 语句未经预览授权，请重新预览后执行`。因此登录用户既无法执行任意 SQL，也无法绕过 preview 的范围校验。
- `sig` = `<签发 epoch 秒>.<base64url(HMAC-SHA256(启动时随机生成的 32 字节密钥, username + 用户权限摘要 + 时间戳 + dbCode + prepared + params))>`（各字段带长度前缀，常量时间比较），绑定用户、其当前 项目/环境/范围/admin 权限与语句，不能跨用户复用；用户权限被改动、程序重启（密钥变化）或超过 60 分钟（`403 预览已过期，请重新预览后执行`）后旧预览失效，需重新预览。
- 账户文件被改成 `{"accounts":[]}`（或所有账户缺 username/password）会被视为"未配置账户"从而关闭鉴权；启动时损坏的账户文件修好后会在下一次 `/api/**` 请求时自动热加载恢复。
- 鉴权关闭时不做任何校验、不输出 `sig`，行为与旧版完全一致。

### 会话与改密

- 登录得到的 token（`SecureRandom` 32 字节 base64url）仅保存在内存，请求时以 `Authorization: Bearer <token>` 携带；前端存 `localStorage['perm-admin-token']`。闲置 12 小时过期（滑动续期），重启即失效。
- 登录用户可在顶栏「修改密码」改本账户密码：校验原密码后只改 `accounts.json` 里目标账户的 `password` 节点（落盘为 PBKDF2WithHmacSHA256 哈希，迭代 120000、盐 16 字节），其余字段原样保留，临时文件 + 原子 move 回写；写失败返回 500 带原因。写成功立即生效，并废弃该用户**其它**会话。

## 技术栈与约定

- JDK 26 运行，`maven.compiler.release=17`；Maven 3.9.16 在 `D:\WorkProject\.tools\apache-maven-3.9.16`（阿里云镜像已配），构建命令：
  `JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-26.0.1.8-hotspot" D:/WorkProject/.tools/apache-maven-3.9.16/bin/mvn -f backend/pom.xml <goal>`
- Spring Boot 3.5.7；动态查询全部走 JdbcTemplate/原生 JDBC；驱动：mysql-connector-j、postgresql、mssql-jdbc、ojdbc11、H2、sqlite-jdbc。
- 动态数据源：按 database.code 懒建 HikariDataSource 缓存；autoInit 库启动时建表+灌演示数据。
- 不用 Lombok；DTO 用 record/简单类。
- 配置文件解析顺序：`PERM_CONFIG` 环境变量 > `perm.config` 属性（`-D`/`--perm.config=`）> `./permissions.json` > `./config/permissions.json` > `../config/permissions.json`（相对工作目录）> exe 所在目录（`jpackage.app-path`）> jar 内置 `classpath:/permissions.json` 兜底。
- 账户文件 `accounts.json`（可选）另行解析：`PERM_ACCOUNTS` > `perm.accounts` > permissions.json 同目录 > `./accounts.json` / `./config/` / `../config/` > exe 旁；无兜底，未找到即不启用鉴权（详见「编辑账户与鉴权」）。
- 前端 .npmrc 使用 `https://registry.npmmirror.com`。
- 原型阶段不写测试代码。

## 运行方式

```bash
# 后端（18917）：工作目录必须是 backend/（数据文件 ./data 与默认配置路径都相对它）
cd backend && java -jar target/perm-admin-1.0.7.jar
# 重新构建（frontend/dist 会被打进 jar 的 /static，18917 同源 serve 页面）：
JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-26.0.1.8-hotspot" \
  "D:/WorkProject/.tools/apache-maven-3.9.16/bin/mvn" -f backend/pom.xml -DskipTests package

# 前端（5173，/api 代理到 18917；仅开发调试页面时需要，日常使用可只跑 jar 开 18917）
cd frontend && npm install && npm run dev
```

### Windows 单 exe 打包与分发

```powershell
powershell -ExecutionPolicy Bypass -File scripts/build-exe.ps1
```

流水线：`npm run build` → `mvn package` → `jpackage` app-image（jlink 裁剪运行时，目标机零依赖）→ Enigma Virtual Box 打便携单 exe（未装 EVB 时降级 7z SFX，再缺则只出目录形态）→ 复制 perm-config skill/合并脚本/设计文档并生成推荐分发 zip。可选参数：`-SkipFrontend`（dist 已最新）、`-AppImageOnly`（只到目录形态）、`-AppVersion`（覆盖 exe 元数据版本，默认读取 backend/pom.xml）。

产物（`release/`）：
- `perm-admin-v<版本>-windows-x64.zip` —— 推荐分发包，内含便携单 exe、外置配置、`accounts.example.json`、`README.md`、`.agents/skills/perm-config/`、`scripts/add-perm-table.mjs` 与 `docs/design.md`
- `perm-admin.exe` —— 便携单 exe（~81MB；**文件名不可改**，jpackage 启动器按自身文件名找 `app\<name>.cfg`）
- `perm-admin\` —— app-image 目录形态，内含同名启动器与 skill/文档，可整目录分发
- `permissions.json` —— 外置默认配置，与 exe 同目录即生效（不存在则用 jar 内置兜底配置）
- `accounts.example.json` —— 编辑账户模板；复制为 `accounts.json` 放 exe 旁并重启即启用登录鉴权。发布物**不**生成 `accounts.json`，且 build-exe.ps1 把 `accounts.json`（与模板）排除出 EVB/7z 单 exe 包（同 `permissions.json`：包内虚拟副本会遮蔽用户外置文件）

目标机用法：优先解压 `perm-admin-v<版本>-windows-x64.zip`，双击其中的 `perm-admin.exe`；控制台窗口保持打开即服务运行，关闭即停止；启动后自动尝试打开浏览器（`-Dperm.openBrowser`，非交互桌面环境失败时手动访问 `http://localhost:18917`）。发行包附带 `perm-config` skill 与配置合并脚本，便于 agent 或用户接入新权限表；合并脚本是可选工具，需 Node.js 18+。
运行时参数可追加：`perm-admin.exe --server.port=9090 --perm.config=D:\conf\x.json --perm.accounts=D:\conf\accounts.json`。

demo 配置自带两个 H2 演示库、erp 项目自带三个 SQLite 演示库（`./data/` 相对 exe 所在目录，autoInit 自动建库建表灌数），均无需外部数据库。

## 已实现要点

- 四级配置树（项目→环境→数据库→权限表），字段映射/otherFields 占位符（`${personId}` `${personName}` `${now}`）。
- 权限/数据范围按**显示名**筛选，后端按各表配置翻译成实际存储值（已验证 "查询" 同时命中 R/Q）。
- 查询跨库打平返回；单表失败收集进 `errors` 不拖垮整体。
- 删除/新增统一走"预览 SQL → 按数据源+表分组 → 逐组事务执行"；页面展示插值 SQL，执行走 prepared+params。
- 新增为 人员×权限×范围 笛卡尔积；不带 id。
- 新增支持 targets 四级多选目标（空=全部）+ 按 label 翻译 + 已有记录去重跳过（skipped/unsupported/errors 明细），详见 iter2-batch-add-redesign.md。
- 批量执行结果统一确认弹窗（成功/失败/跳过/不支持分区），详见 iter3-execute-result.md。
- 查询筛选四级与权限/范围均支持多选数组契约；查询结果表格支持列宽拖动、表头多键排序与结果集筛选（iter5 起为虚拟滚动表格、查询不再限制每表 500 行，详见 iter5-unlimited-virtual-table.md）；新增权限页多选支持一键全选，详见 iter4-query-table-enhancements.md。
- 配置热重载：POST /api/config/reload；`.agents/skills/perm-config` skill + `scripts/add-perm-table.mjs` 辅助 agent 接入新表配置。鉴权开启时 reload 需管理员 Bearer token（先 `POST /api/auth/login`）。
- 编辑账户鉴权（v1.0.7，可选）：外置 `accounts.json` 控制登录；未登录只能查询，删除/新增需登录并受 项目/环境/数据范围 限制（严格 403），查看/重载配置需管理员；execute 校验 preview 签名 `sig`；登录用户可改自己密码并回写 `accounts.json`。前端新增 `GET /api/config/meta` 匿名下拉数据源；账户文件不存在时与旧版完全一致。详见 iter6-edit-accounts.md。

## 已知限制（原型）

- 查询不分页、不限行数（已移除 `LIMIT`，SQL 对各方言通用）；超大结果集的网络传输与浏览器内存占用随行数增长，渲染由虚拟滚动保证流畅。
- autoInit 建表语法适配 H2/MySQL/SQLite（`AUTOINCREMENT`），仅用于内置演示。
- `${now}` 以时间戳字符串传参，严格类型列可能需 CAST。
- `database.code` 必须全局唯一（execute 按 dbCode 定位数据源）。
- 删除按 personId+scope+permission(+personName) 条件匹配，与该唯一性约定一致。
- 鉴权会话在内存，重启失效；无登录失败限流；`sig` 密钥随进程随机，重启后需重新预览。
- 账户文件明文密码是人工编辑的便利形式；通过界面改密后落盘为 PBKDF2 哈希（手改回明文可重置）。
- 鉴权只保护本工具的 API，不限制直连数据库；`admin` 与编辑范围正交，不会自动放开编辑范围。

