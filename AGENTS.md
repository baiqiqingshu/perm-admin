# perm-admin

本地权限管理工具：JSON 配置接入多项目权限表，跨库查询/批量增删，写操作先预览 SQL 再执行。

## 结构
- `backend/` Spring Boot 3.5.7 + JdbcTemplate 动态多数据源（端口 18917）
- `frontend/` Vite + Vue3 + Element Plus（端口 5173，/api 代理 18917）
- `config/permissions.json` 唯一配置事实来源（demo 含 H2 autoInit 演示库）
- `config/accounts.json` 可选，编辑账户（登录鉴权）：不存在则无登录、行为同 1.0.6；存在则未登录只能查询、删除/新增需登录并受项目/环境/范围限制、查看/重载配置需 `admin`；模板 `config/accounts.example.json`，`accounts.json` 含密码勿提交
- `docs/design.md` 配置 Schema + API 契约 + 编辑账户与鉴权 + 运行方式 + 已知限制（鉴权设计细节见 `docs/iter6-edit-accounts.md`）

## 构建/运行
```bash
# Maven 在 D:\WorkProject\.tools\apache-maven-3.9.16（阿里云镜像已配），JDK 需指定：
JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-26.0.1.8-hotspot" \
  "D:/WorkProject/.tools/apache-maven-3.9.16/bin/mvn" -f backend/pom.xml -DskipTests package
cd backend && java -jar target/perm-admin-1.0.7.jar   # 工作目录必须 backend/；frontend/dist 已打进 /static，18917 同源出页面

cd frontend && npm install && npm run dev             # npm 走 .npmrc npmmirror

# Windows 单 exe 一键打包（npm build → jar → jpackage app-image → EVB/7zSFX）：
powershell -ExecutionPolicy Bypass -File scripts/build-exe.ps1   # 产物在 release/
```

## 分发（内网）
优先分发 `release/perm-admin-v<版本>-windows-x64.zip`：内含 `perm-admin.exe`（名字不可改）、`permissions.json`、`accounts.example.json`（账户模板，复制为 `accounts.json` 放 exe 旁并重启即启用登录；发布物不含真实 `accounts.json`）、`README.md`、`.agents/skills/perm-config/`、`scripts/add-perm-table.mjs` 与 `docs/design.md`，解压双击即用，零依赖（可选合并脚本需 Node.js 18+）。也可整目录分发 `release/perm-admin/`。
配置解析：PERM_CONFIG 环境变量 > `--perm.config=` > ./permissions.json > ./config/ > ../config/ > exe 旁（jpackage.app-path）> jar 内置兜底。注意：build-exe.ps1 已把 permissions.json 排除出 EVB/7z 包，否则包内虚拟副本会遮蔽用户外置配置。
账户文件解析：PERM_ACCOUNTS 环境变量 > `--perm.accounts=` > permissions.json 同目录 > ./accounts.json > ./config/ > ../config/ > exe 旁；未找到=不启用鉴权，无 jar 内置兜底；accounts.json 同样被排除出 EVB/7z 包。鉴权开启时 `POST /api/config/reload` 需管理员 Bearer token。

## 约定
- 不用 Lombok；不写测试（原型阶段）；前后端契约以 docs/design.md 为准。
- `database.code` 全局唯一；删除唯一性 = 用户×数据范围×权限。
