package com.perm.admin.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.perm.admin.auth.AuthUser;
import com.perm.admin.auth.EditGuard;
import com.perm.admin.auth.StatementSigner;
import com.perm.admin.common.ApiException;
import com.perm.admin.config.ConfigModel.DatabaseNode;
import com.perm.admin.config.ConfigModel.FieldMapping;
import com.perm.admin.config.ConfigModel.Option;
import com.perm.admin.config.ConfigModel.PermTable;
import com.perm.admin.config.ConfigService;
import com.perm.admin.config.ConfigService.ResolvedTable;
import com.perm.admin.config.DataSourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 权限查询 / SQL 预览 / SQL 执行。
 */
@Service
public class PermissionService {

    private static final Logger log = LoggerFactory.getLogger(PermissionService.class);

    /** label 过滤翻译失败哨兵：该表无此 label 且 raw value 也不匹配 -> 跳过该表 */
    private static final String SKIP_TABLE = "SKIP_TABLE";

    private final ConfigService configService;
    private final DataSourceManager dataSourceManager;
    private final StatementSigner statementSigner;

    public PermissionService(ConfigService configService, DataSourceManager dataSourceManager,
                             StatementSigner statementSigner) {
        this.configService = configService;
        this.dataSourceManager = dataSourceManager;
        this.statementSigner = statementSigner;
    }

    // ---------- DTO ----------

    public record QueryRequest(String project, String environment, String database, String tableCode,
                               String permissionLabel, String scopeLabel, String keyword,
                               List<String> projects, List<String> environments,
                               List<String> databases, List<String> tableCodes,
                               List<String> permissionLabels, List<String> scopeLabels) {
    }

    public record PreviewRequest(String type, String project, String environment, String database,
                                 String tableCode, Targets targets,
                                 List<DeleteItem> items, List<Person> persons,
                                 List<String> permissions, List<String> scopes,
                                 List<String> permissionLabels, List<String> scopeLabels,
                                 List<JsonNode> rows) {
    }

    /** insert 新契约的目标过滤：各级均为可选多选，空/缺省 = 该级不筛选。 */
    public record Targets(List<String> projects, List<String> environments,
                          List<String> databases, List<String> tableCodes) {
    }

    public record DeleteItem(String project, String environment, String database, String tableCode,
                             String personId, String personName, String scopeValue, String permissionValue) {
    }

    public record Person(String id, String name) {
    }

    public record GroupDto(String key, String dbCode, String dbName, String jdbcUrl, String tableName,
                           List<SqlBuilder.Statement> statements) {
    }

    public record ExecRequest(List<ExecGroup> groups) {
    }

    public record ExecGroup(String key, String dbCode, String dbName, String jdbcUrl, String tableName,
                            List<ExecStatement> statements) {
    }

    /** sig：预览阶段签发的语句签名，仅鉴权开启时要求且校验。 */
    public record ExecStatement(String sql, String prepared, List<Object> params, String sig) {
    }

    // ---------- 查询 ----------

    public Map<String, Object> query(QueryRequest req) {
        List<ResolvedTable> targets = resolveQueryTargets(req);
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Map<String, Object>> errors = new ArrayList<>();
        for (ResolvedTable rt : targets) {
            try {
                rows.addAll(queryTable(rt, req));
            } catch (Exception e) {
                log.warn("查询表失败 {}.{}: {}", rt.database().code, rt.table().tableName, e.getMessage());
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("tableCode", rt.table().code);
                err.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                errors.add(err);
            }
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("rows", rows);
        resp.put("errors", errors);
        return resp;
    }

    private List<Map<String, Object>> queryTable(ResolvedTable rt, QueryRequest req) {
        PermTable t = rt.table();
        FieldMapping f = t.fields;

        // label -> 该表实际存储 value；该表无此 label 且 value 也不匹配则跳过该表
        List<String> permFilters = translateFilters(t.permissions,
                singleOrMulti(req.permissionLabel(), req.permissionLabels()));
        if (permFilters != null && permFilters.isEmpty()) {
            return List.of();
        }
        List<String> scopeFilters = translateFilters(t.scopes,
                singleOrMulti(req.scopeLabel(), req.scopeLabels()));
        if (scopeFilters != null && scopeFilters.isEmpty()) {
            return List.of();
        }

        StringBuilder select = new StringBuilder(f.personId);
        if (hasText(f.personName)) {
            select.append(", ").append(f.personName);
        }
        select.append(", ").append(f.scope).append(", ").append(f.permission);

        StringBuilder sql = new StringBuilder("SELECT ").append(select)
                .append(" FROM ").append(t.tableName).append(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (hasText(req.keyword())) {
            sql.append(" AND (").append(f.personId).append(" LIKE ?");
            params.add("%" + req.keyword().trim() + "%");
            if (hasText(f.personName)) {
                sql.append(" OR ").append(f.personName).append(" LIKE ?");
                params.add("%" + req.keyword().trim() + "%");
            }
            sql.append(')');
        }
        if (permFilters != null) {
            sql.append(" AND ").append(f.permission).append(" IN (")
                    .append(String.join(", ", permFilters.stream().map(v -> "?").toList()))
                    .append(")");
            params.addAll(permFilters);
        }
        if (scopeFilters != null) {
            sql.append(" AND ").append(f.scope).append(" IN (")
                    .append(String.join(", ", scopeFilters.stream().map(v -> "?").toList()))
                    .append(")");
            params.addAll(scopeFilters);
        }

        DataSource ds = dataSourceManager.get(rt.database().code);
        JdbcTemplate jt = new JdbcTemplate(ds);
        return jt.query(sql.toString(), (rs, rowNum) -> {
            String scopeValue = rs.getString(f.scope);
            String permValue = rs.getString(f.permission);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("project", rt.project().code);
            m.put("projectName", rt.project().name);
            m.put("environment", rt.environment().code);
            m.put("environmentName", rt.environment().name);
            m.put("database", rt.database().code);
            m.put("databaseName", rt.database().name);
            m.put("tableCode", t.code);
            m.put("tableName", t.tableName);
            m.put("personId", rs.getString(f.personId));
            m.put("personName", hasText(f.personName) ? rs.getString(f.personName) : null);
            m.put("scopeValue", scopeValue);
            m.put("scopeLabel", labelOf(t.scopes, scopeValue));
            m.put("permissionValue", permValue);
            m.put("permissionLabel", labelOf(t.permissions, permValue));
            return m;
        }, params.toArray());
    }

    private List<ResolvedTable> resolveQueryTargets(QueryRequest req) {
        return configService.resolveTablesMulti(
                singleOrMulti(req.project(), req.projects()),
                singleOrMulti(req.environment(), req.environments()),
                singleOrMulti(req.database(), req.databases()),
                singleOrMulti(req.tableCode(), req.tableCodes()));
    }

    private List<String> singleOrMulti(String single, List<String> multi) {
        if (hasText(single)) {
            return List.of(single.trim());
        }
        return normalizeFilterValues(multi);
    }

    private List<String> normalizeFilterValues(List<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String value : values) {
            if (hasText(value)) {
                normalized.add(value.trim());
            }
        }
        return normalized.isEmpty() ? null : new ArrayList<>(normalized);
    }

    private List<String> translateFilters(List<Option> options, List<String> filters) {
        if (filters == null || filters.isEmpty()) {
            return null;
        }
        Set<String> translatedValues = new LinkedHashSet<>();
        for (String filter : filters) {
            String translated = translateFilter(options, filter);
            if (translated != null && !SKIP_TABLE.equals(translated)) {
                translatedValues.add(translated);
            }
        }
        return new ArrayList<>(translatedValues);
    }

    /**
     * 过滤值翻译：null/空白 -> 不过滤(返回 null)；匹配到 label 或 value -> 返回实际 value；
     * 否则返回 SKIP_TABLE 跳过该表。
     */
    private String translateFilter(List<Option> options, String filter) {
        if (!hasText(filter)) {
            return null;
        }
        if (options == null) {
            return SKIP_TABLE;
        }
        for (Option o : options) {
            if (filter.equals(o.label)) {
                return o.value;
            }
        }
        for (Option o : options) {
            if (filter.equals(o.value)) {
                return o.value;
            }
        }
        return SKIP_TABLE;
    }

    private String labelOf(List<Option> options, String value) {
        if (value == null) {
            return null;
        }
        for (Option o : options) {
            if (value.equals(o.value)) {
                return o.label;
            }
        }
        return value;
    }

    // ---------- 预览 ----------

    /**
     * @param user 当前登录账户；null 表示鉴权关闭（不做任何编辑权限校验，响应不含 sig，与旧版完全一致）。
     *             非 null 时严格校验 项目/环境/数据范围（任一违规整体 403），并给每条语句签发 sig。
     */
    public Map<String, Object> preview(PreviewRequest req, AuthUser user) {
        if (req == null || !hasText(req.type())) {
            throw ApiException.badRequest("type 必填（insert 或 delete）");
        }
        return switch (req.type()) {
            case "delete" -> previewDelete(req, user);
            case "insert" -> previewInsert(req, user);
            default -> throw ApiException.badRequest("不支持的预览类型: " + req.type());
        };
    }

    private Map<String, Object> previewDelete(PreviewRequest req, AuthUser user) {
        if (req.items() == null || req.items().isEmpty()) {
            throw ApiException.badRequest("删除预览 items 不能为空");
        }
        EditGuard guard = new EditGuard(user);
        Map<String, GroupAcc> groups = new LinkedHashMap<>();
        for (DeleteItem item : req.items()) {
            ResolvedTable rt = resolveUnique(item.project(), item.environment(),
                    item.database(), item.tableCode());
            guard.checkTable(rt);
            guard.checkScope(rt.table().scopes, item.scopeValue(), null);
            SqlBuilder.Statement st = SqlBuilder.buildDelete(rt.table(), item.personId(),
                    item.personName(), item.scopeValue(), item.permissionValue());
            acc(groups, rt).statements.add(st);
        }
        guard.assertAllowed();
        return Map.of("groups", toGroupDtos(groups, user));
    }

    /**
     * insert 预览（iter2 新契约 + 旧契约兼容）：
     * - 目标表 = targets 各级多选过滤（缺省/空 = 不筛选）命中的全部 (database, table)；
     *   旧字段 project/environment/database/tableCode 存在时视为该级单元素 targets 并优先。
     * - 权限/范围：旧字段 permissions/scopes（裸 value）存在时优先直接用 value；
     *   否则 permissionLabels/scopeLabels 按各表配置翻译 value，表内无该 label -> 记入 unsupported。
     * - 去重：每表先查 personF IN (...) 的已有 (personId, scopeValue, permissionValue) 三元组，
     *   已存在 -> 记入 skipped 不生成 INSERT；查询失败记 errors 并照常生成（不整体失败）。
     * - persons 为空/无目标表/全部 label 不受支持 -> 200 + 空 groups（persons 字段缺失才 400）。
     */
    private Map<String, Object> previewInsert(PreviewRequest req, AuthUser user) {
        if (req.rows() != null) {
            return previewInsertRows(req, user);
        }
        if (req.persons() == null) {
            throw ApiException.badRequest("新增预览 persons 不能为空");
        }
        // 旧字段（裸 value）存在时优先；否则用 label 列表
        boolean rawPerm = req.permissions() != null;
        boolean rawScope = req.scopes() != null;
        List<String> permReqs = rawPerm ? req.permissions() : req.permissionLabels();
        List<String> scopeReqs = rawScope ? req.scopes() : req.scopeLabels();
        if (permReqs == null) {
            throw ApiException.badRequest("新增预览 permissions 或 permissionLabels 必填");
        }
        if (scopeReqs == null) {
            throw ApiException.badRequest("新增预览 scopes 或 scopeLabels 必填");
        }

        List<ResolvedTable> targets = resolveTargets(req);
        List<String> personIds = req.persons().stream()
                .map(Person::id).filter(Objects::nonNull).distinct().toList();

        // 鉴权开启：先校验全部命中的目标表（项目/环境）与解析出的数据范围，任一违规整体 403（先于去重查询）
        EditGuard guard = new EditGuard(user);
        if (guard.enabled()) {
            for (ResolvedTable rt : targets) {
                guard.checkTable(rt);
                List<Sel> checkScopes = resolveOptions(rt.table().scopes, scopeReqs, rawScope,
                        rt.database().code, rt.table().tableName, "scope", new ArrayList<>());
                for (Sel s : checkScopes) {
                    guard.checkScope(rt.table().scopes, s.value(), s.display());
                }
            }
            guard.assertAllowed();
        }

        Map<String, GroupAcc> groups = new LinkedHashMap<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        List<Map<String, Object>> unsupported = new ArrayList<>();
        List<Map<String, Object>> errors = new ArrayList<>();

        for (ResolvedTable rt : targets) {
            PermTable t = rt.table();
            String dbCode = rt.database().code;
            String tableName = t.tableName;

            List<Sel> perms = resolveOptions(t.permissions, permReqs, rawPerm,
                    dbCode, tableName, "permission", unsupported);
            List<Sel> scopes = resolveOptions(t.scopes, scopeReqs, rawScope,
                    dbCode, tableName, "scope", unsupported);
            if (perms.isEmpty() || scopes.isEmpty() || req.persons().isEmpty()) {
                continue;
            }

            Set<List<String>> existing;
            try {
                existing = loadExisting(rt, personIds);
            } catch (Exception e) {
                log.warn("去重查询失败 {}.{}: {}", dbCode, tableName, e.getMessage());
                errors.add(entry("dbCode", dbCode, "tableName", tableName, "error", msg(e)));
                existing = new HashSet<>();
            }

            GroupAcc acc = null;
            for (Person person : req.persons()) {
                for (Sel perm : perms) {
                    for (Sel scope : scopes) {
                        if (!existing.add(Arrays.asList(person.id(), scope.value(), perm.value()))) {
                            skipped.add(entry("dbCode", dbCode, "tableName", tableName,
                                    "personId", person.id(),
                                    "permissionLabel", perm.display(), "scopeLabel", scope.display()));
                            continue;
                        }
                        if (acc == null) {
                            acc = acc(groups, rt);
                        }
                        acc.statements.add(SqlBuilder.buildInsert(t, person.id(),
                                person.name(), scope.value(), perm.value()));
                    }
                }
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("groups", toGroupDtos(groups, user));
        resp.put("skipped", skipped);
        resp.put("unsupported", unsupported);
        resp.put("errors", errors);
        return resp;
    }

    private record InsertGrant(ResolvedTable target, Person person, Sel permission, Sel scope) {
    }

    private Map<String, Object> previewInsertRows(PreviewRequest req, AuthUser user) {
        EditGuard guard = new EditGuard(user);
        List<InsertGrant> grants = new ArrayList<>();
        List<Map<String, Object>> unsupported = new ArrayList<>();
        for (int i = 0; i < req.rows().size(); i++) {
            int line = i + 1;
            JsonNode row = req.rows().get(i);
            if (row == null || !row.isObject()) {
                throw rowError(line, "必须是对象");
            }
            JsonNode name = row.get("name");
            if (name != null && !name.isNull() && !name.isTextual()) {
                throw rowError(line, "name 必须是字符串");
            }
            Person person = new Person(rowText(row, "id", line, true),
                    name == null || name.isNull() ? null : name.textValue().trim());
            String permission = rowText(row, "permissionLabel", line, false);
            String scope = rowText(row, "scopeLabel", line, false);
            List<ResolvedTable> targets = resolveRowTargets(req, row, line);
            targets.forEach(guard::checkTable);
            List<String> permReqs = permission != null ? List.of(permission)
                    : req.permissions() != null ? req.permissions() : req.permissionLabels();
            List<String> scopeReqs = scope != null ? List.of(scope)
                    : req.scopes() != null ? req.scopes() : req.scopeLabels();
            if (permReqs == null || permReqs.isEmpty() || scopeReqs == null || scopeReqs.isEmpty()) {
                throw rowError(line, "缺少有效权限或数据范围，请填写行属性或全局选项");
            }
            int start = grants.size();
            for (ResolvedTable rt : targets) {
                PermTable table = rt.table();
                List<Sel> perms = permission != null
                        ? strictRowOptions(table.permissions, permission, line, "permissionLabel")
                        : resolveOptions(table.permissions, permReqs, req.permissions() != null,
                                rt.database().code, table.tableName, "permission", unsupported);
                List<Sel> scopes = scope != null
                        ? strictRowOptions(table.scopes, scope, line, "scopeLabel")
                        : resolveOptions(table.scopes, scopeReqs, req.scopes() != null,
                                rt.database().code, table.tableName, "scope", unsupported);
                for (Sel selectedScope : scopes) {
                    guard.checkScope(table.scopes, selectedScope.value(), selectedScope.display());
                }
                for (Sel perm : perms) {
                    for (Sel selectedScope : scopes) {
                        grants.add(new InsertGrant(rt, person, perm, selectedScope));
                    }
                }
            }
            if (grants.size() == start) {
                throw rowError(line, "权限、数据范围和目标表无有效匹配");
            }
        }
        // 鉴权开启：任一目标表（项目/环境）或数据范围越权 -> 整体 403（先于去重查询）
        guard.assertAllowed();

        Map<String, GroupAcc> groups = new LinkedHashMap<>();
        Map<String, List<InsertGrant>> byTable = new LinkedHashMap<>();
        for (InsertGrant grant : grants) {
            String key = grant.target().database().code + "|" + grant.target().table().tableName;
            byTable.computeIfAbsent(key, k -> new ArrayList<>()).add(grant);
        }
        List<Map<String, Object>> skipped = new ArrayList<>();
        List<Map<String, Object>> errors = new ArrayList<>();
        for (List<InsertGrant> tableGrants : byTable.values()) {
            ResolvedTable rt = tableGrants.get(0).target();
            Set<List<String>> existing;
            try {
                existing = loadExisting(rt, tableGrants.stream().map(g -> g.person().id()).distinct().toList());
            } catch (Exception e) {
                log.warn("去重查询失败 {}.{}: {}", rt.database().code, rt.table().tableName, e.getMessage());
                errors.add(entry("dbCode", rt.database().code, "tableName", rt.table().tableName, "error", msg(e)));
                existing = new HashSet<>();
            }
            for (InsertGrant grant : tableGrants) {
                if (!existing.add(Arrays.asList(grant.person().id(), grant.scope().value(), grant.permission().value()))) {
                    skipped.add(entry("dbCode", rt.database().code, "tableName", rt.table().tableName,
                            "personId", grant.person().id(), "permissionLabel", grant.permission().display(),
                            "scopeLabel", grant.scope().display()));
                    continue;
                }
                acc(groups, grant.target()).statements.add(SqlBuilder.buildInsert(grant.target().table(),
                        grant.person().id(), grant.person().name(), grant.scope().value(), grant.permission().value()));
            }
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("groups", toGroupDtos(groups, user));
        resp.put("skipped", skipped);
        resp.put("unsupported", unsupported);
        resp.put("errors", errors);
        return resp;
    }

    private List<ResolvedTable> resolveRowTargets(PreviewRequest req, JsonNode row, int line) {
        String project = rowText(row, "projectName", line, false);
        String environment = rowText(row, "environmentName", line, false);
        String database = rowText(row, "databaseName", line, false);
        String table = rowText(row, "tableTitle", line, false);
        Targets global = req.targets();
        List<ResolvedTable> targets = configService.resolveTablesMulti(
                project != null ? null : hasText(req.project()) ? List.of(req.project()) : global == null ? null : global.projects(),
                environment != null ? null : hasText(req.environment()) ? List.of(req.environment()) : global == null ? null : global.environments(),
                database != null ? null : hasText(req.database()) ? List.of(req.database()) : global == null ? null : global.databases(),
                table != null ? null : hasText(req.tableCode()) ? List.of(req.tableCode()) : global == null ? null : global.tableCodes())
                .stream().filter(rt -> (project == null || project.equals(rt.project().name))
                        && (environment == null || environment.equals(rt.environment().name))
                        && (database == null || database.equals(rt.database().name))
                        && (table == null || table.equals(rt.table().name))).toList();
        if (targets.isEmpty()) {
            throw rowError(line, "项目/环境/数据库/表名称无有效匹配");
        }
        if ((project != null && targets.stream().map(ResolvedTable::project).distinct().count() > 1)
                || (environment != null && targets.stream().map(ResolvedTable::environment).distinct().count() > 1)
                || (database != null && targets.stream().map(ResolvedTable::database).distinct().count() > 1)
                || (table != null && targets.stream().map(ResolvedTable::table).distinct().count() > 1)) {
            throw rowError(line, "项目/环境/数据库/表显示名称存在歧义，请补全上下文");
        }
        return targets;
    }

    private List<Sel> strictRowOptions(List<Option> options, String label, int line, String field) {
        List<Option> matches = options.stream().filter(o -> label.equals(o.label)).toList();
        if (matches.size() > 1) {
            throw rowError(line, field + " 显示 label 存在歧义: " + label);
        }
        if (matches.isEmpty()) {
            throw rowError(line, field + " 在目标表中没有匹配的显示 label: " + label);
        }
        if (!hasText(matches.get(0).value)) {
            throw rowError(line, field + " 没有有效配置值: " + label);
        }
        return List.of(new Sel(label, matches.get(0).value));
    }

    private String rowText(JsonNode row, String field, int line, boolean required) {
        if (!row.has(field)) {
            if (required) {
                throw rowError(line, field + " 必填");
            }
            return null;
        }
        JsonNode value = row.get(field);
        if (!value.isTextual() || !hasText(value.textValue())) {
            throw rowError(line, field + " 必须是非空字符串且每行只能填写一个值");
        }
        return value.textValue().trim();
    }

    private ApiException rowError(int line, String message) {
        return ApiException.badRequest("第 " + line + " 行: " + message);
    }

    /** 已选中的 权限/范围 项：display 用于 skipped 回填（label 或裸 value），value 为实际存储值。 */
    private record Sel(String display, String value) {
    }

    /**
     * 把请求的 label（或裸 value）列表按某张表的配置翻译为实际 value 列表；
     * label 模式下表内无该 label -> 记 unsupported 并跳过该 label。
     */
    private List<Sel> resolveOptions(List<Option> options, List<String> requested, boolean raw,
                                     String dbCode, String tableName, String type,
                                     List<Map<String, Object>> unsupported) {
        List<Sel> out = new ArrayList<>();
        for (String req : requested) {
            if (raw) {
                out.add(new Sel(req, req));
                continue;
            }
            String value = valueOfLabel(options, req);
            if (value == null) {
                unsupported.add(entry("dbCode", dbCode, "tableName", tableName,
                        "type", type, "label", req));
            } else {
                out.add(new Sel(req, value));
            }
        }
        return out;
    }

    /** label -> value（仅匹配 label，不匹配 raw value）；无此 label 返回 null。 */
    private String valueOfLabel(List<Option> options, String label) {
        if (label == null) {
            return null;
        }
        for (Option o : options) {
            if (label.equals(o.label)) {
                return o.value;
            }
        }
        return null;
    }

    /** 合并 targets 与旧单值字段：旧字段存在时优先作为该级单元素列表。 */
    private List<ResolvedTable> resolveTargets(PreviewRequest req) {
        Targets t = req.targets();
        List<String> projects = hasText(req.project()) ? List.of(req.project())
                : (t != null ? t.projects() : null);
        List<String> envs = hasText(req.environment()) ? List.of(req.environment())
                : (t != null ? t.environments() : null);
        List<String> dbs = hasText(req.database()) ? List.of(req.database())
                : (t != null ? t.databases() : null);
        List<String> tables = hasText(req.tableCode()) ? List.of(req.tableCode())
                : (t != null ? t.tableCodes() : null);
        return configService.resolveTablesMulti(projects, envs, dbs, tables);
    }

    /**
     * 查某表已有 (personId, scopeValue, permissionValue) 三元组：
     * SELECT personF, scopeF, permF FROM t WHERE personF IN (?, ...)。
     */
    private Set<List<String>> loadExisting(ResolvedTable rt, List<String> personIds) {
        Set<List<String>> existing = new HashSet<>();
        if (personIds.isEmpty()) {
            return existing;
        }
        PermTable t = rt.table();
        FieldMapping f = t.fields;
        String marks = String.join(", ", personIds.stream().map(id -> "?").toList());
        String sql = "SELECT " + f.personId + ", " + f.scope + ", " + f.permission
                + " FROM " + t.tableName + " WHERE " + f.personId + " IN (" + marks + ")";
        DataSource ds = dataSourceManager.get(rt.database().code);
        JdbcTemplate jt = new JdbcTemplate(ds);
        List<List<String>> rows = jt.query(sql,
                (rs, rowNum) -> Arrays.asList(rs.getString(1), rs.getString(2), rs.getString(3)),
                personIds.toArray());
        existing.addAll(rows);
        return existing;
    }

    /** 构造有序 map 响应条目（成对的 key/value 参数）。 */
    private static Map<String, Object> entry(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private ResolvedTable resolveUnique(String project, String env, String db, String tableCode) {
        List<ResolvedTable> list = configService.resolveTables(project, env, db, tableCode);
        if (list.isEmpty()) {
            throw ApiException.badRequest("未找到匹配的权限表");
        }
        if (list.size() > 1) {
            throw ApiException.badRequest("权限表定位不唯一（匹配到 " + list.size()
                    + " 张表），请补全项目/环境/数据库/表编码");
        }
        return list.get(0);
    }

    private GroupAcc acc(Map<String, GroupAcc> groups, ResolvedTable rt) {
        DatabaseNode d = rt.database();
        PermTable t = rt.table();
        String key = d.code + "|" + t.tableName;
        return groups.computeIfAbsent(key, k -> new GroupAcc(k, d.code, d.name, d.jdbcUrl, t.tableName));
    }

    /** user 非 null（鉴权开启）时给每条语句签发 sig（绑定 username + dbCode + prepared + params）。 */
    private List<GroupDto> toGroupDtos(Map<String, GroupAcc> groups, AuthUser user) {
        return groups.values().stream()
                .map(g -> new GroupDto(g.key, g.dbCode, g.dbName, g.jdbcUrl, g.tableName,
                        user == null ? g.statements : signAll(g, user)))
                .toList();
    }

    private List<SqlBuilder.Statement> signAll(GroupAcc g, AuthUser user) {
        List<SqlBuilder.Statement> signed = new ArrayList<>(g.statements.size());
        for (SqlBuilder.Statement st : g.statements) {
            signed.add(st.withSig(statementSigner.sign(user, g.dbCode, st.prepared(), st.params())));
        }
        return signed;
    }

    private static class GroupAcc {
        final String key;
        final String dbCode;
        final String dbName;
        final String jdbcUrl;
        final String tableName;
        final List<SqlBuilder.Statement> statements = new ArrayList<>();

        GroupAcc(String key, String dbCode, String dbName, String jdbcUrl, String tableName) {
            this.key = key;
            this.dbCode = dbCode;
            this.dbName = dbName;
            this.jdbcUrl = jdbcUrl;
            this.tableName = tableName;
        }
    }

    // ---------- 执行 ----------

    /**
     * @param user 当前登录账户；null 表示鉴权关闭（不校验 sig，行为与旧版一致）。
     *             非 null 时每条语句必须带预览签发且校验通过的 sig，否则整个请求 403（先于任何执行）。
     */
    public Map<String, Object> execute(ExecRequest req, AuthUser user) {
        if (req == null || req.groups() == null || req.groups().isEmpty()) {
            throw ApiException.badRequest("执行请求 groups 不能为空");
        }
        if (user != null) {
            verifySignatures(req, user);
        }
        List<Map<String, Object>> results = new ArrayList<>();
        for (ExecGroup g : req.groups()) {
            String key = hasText(g.key()) ? g.key() : g.dbCode() + "|" + g.tableName();
            DataSource ds;
            try {
                ds = dataSourceManager.get(g.dbCode());
            } catch (Exception e) {
                results.add(result(key, false, 0, "数据源获取失败: " + msg(e)));
                continue;
            }
            results.add(runGroup(ds, key, g));
        }
        return Map.of("results", results);
    }

    /**
     * 先逐条验 HMAC（绑定用户名、当前权限摘要、dbCode、prepared、params、签发时间）；
     * 任一语句 HMAC 不通过 -> 统一文案 403；全部 HMAC 通过但存在过期 sig -> 过期文案 403。
     * 用户权限在预览后变化会导致 HMAC 不匹配，与篡改使用同一文案。
     */
    private void verifySignatures(ExecRequest req, AuthUser user) {
        boolean expired = false;
        for (ExecGroup g : req.groups()) {
            if (g == null) {
                throw unauthorizedStatement();
            }
            if (g.statements() == null) {
                continue;
            }
            for (ExecStatement s : g.statements()) {
                if (s == null) {
                    throw unauthorizedStatement();
                }
                StatementSigner.Result r = statementSigner.verify(user, g.dbCode(), s.prepared(),
                        s.params(), s.sig());
                if (r == StatementSigner.Result.INVALID) {
                    throw unauthorizedStatement();
                }
                if (r == StatementSigner.Result.EXPIRED) {
                    expired = true;
                }
            }
        }
        if (expired) {
            throw new ApiException(403, "预览已过期，请重新预览后执行");
        }
    }

    private static ApiException unauthorizedStatement() {
        return new ApiException(403, "语句未经预览授权，请重新预览后执行");
    }

    /** 每组一个事务：全成功 commit，任一失败 rollback 并记录 error，继续处理后续组。 */
    private Map<String, Object> runGroup(DataSource ds, String key, ExecGroup g) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            int rows = 0;
            try {
                if (g.statements() != null) {
                    for (ExecStatement s : g.statements()) {
                        try (PreparedStatement ps = c.prepareStatement(s.prepared())) {
                            List<Object> params = s.params() == null ? List.of() : s.params();
                            for (int i = 0; i < params.size(); i++) {
                                ps.setObject(i + 1, params.get(i));
                            }
                            rows += ps.executeUpdate();
                        }
                    }
                }
                c.commit();
                return result(key, true, rows, null);
            } catch (Exception e) {
                try {
                    c.rollback();
                } catch (Exception rollbackEx) {
                    log.warn("回滚失败 {}: {}", key, rollbackEx.getMessage());
                }
                return result(key, false, rows, msg(e));
            }
        } catch (Exception e) {
            return result(key, false, 0, msg(e));
        }
    }

    private Map<String, Object> result(String key, boolean success, int rows, String error) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("success", success);
        m.put("rows", rows);
        m.put("error", error);
        return m;
    }

    private static String msg(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private static boolean hasText(String s) {
        return ConfigService.hasText(s);
    }
}
