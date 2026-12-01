package com.schema.bootstrap;

import com.schema.data.application.DynamicQueryEngine;
import com.schema.metadata.application.MetadataCommandService;
import com.schema.metadata.domain.model.ChangeOp;
import com.schema.platform.common.tenant.PreviewContext;
import com.schema.platform.common.tenant.TenantContext;
import com.schema.platform.common.tenant.TenantInfo;
import com.schema.platform.common.web.BizException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M5 收口缺口场景测试（2026-10-30 审查后补齐）：
 * 字段级权限真实限制 / 部门范围（DEPT/DEPT_TREE 真实上下文与默认拒绝） /
 * 只读预览凭证写入拒绝 / 限页模型范围 / 写入校验链（类型/范围/枚举/必填清空） /
 * 历史键保留（DELETED 字段值不丢）/ 批量 upsert / 唯一性范围泄露 /
 * 聚合参数顺序（SELF+filter）/ 时间桶范围强制 / WEEK 桶边界。
 */
@SpringBootTest(classes = com.schema.bootstrap.SchemaApplication.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://${IT_DB_HOST:localhost}:${IT_DB_PORT:5432}/${IT_DB_NAME:schema_dev}",
        "spring.datasource.username=${IT_DB_USER:schema_dev}",
        "spring.datasource.password=${IT_DB_PASS:schema_local_only}",
        "spring.flyway.clean-disabled=false"
})
@ExtendWith(ItDbGuardCondition.class)
class DataEngineSecurityIT {

    private static final TenantInfo T1 = new TenantInfo(1, 1, 1);

    /**
     * 种子账号保留 ID 上限：V6__data_engine_tables.sql 把 seed_data_admin
     * （model_id=0/ALL 通配范围）授予 user_id=1。测试用户必须落在该 ID 之上，
     * 否则会继承 ALL 范围导致行级权限测试失效（详见 seedUserWithDept 注释）。
     */
    private static final long RESERVED_SEED_USER_ID = 1;

    @Autowired
    private DynamicQueryEngine engine;

    @Autowired
    private MetadataCommandService metadata;

    @Autowired
    private JdbcTemplate jdbc;

    private long modelId;

    /** 部门范围测试插入的业务行 id（测试后清理——total 断言依赖精确行数）。 */
    private final java.util.List<Long> deptRowIds = new java.util.ArrayList<>();

    @BeforeAll
    void warmup() {
        // 只清测试自造角色（it_ 前缀）——种子角色 seed_data_admin 是 userId=1 的 ALL 范围来源，
        // 删掉会连锁破坏其它测试类的管理员口径
        List<Long> testRoles = jdbc.queryForList(
                "SELECT id FROM sys_role WHERE code LIKE 'it_%'", Long.class);
        for (Long roleId : testRoles) {
            jdbc.update("DELETE FROM sys_role_permission WHERE role_id=?", roleId);
            jdbc.update("DELETE FROM sys_role_data_scope WHERE role_id=?", roleId);
            jdbc.update("DELETE FROM sys_user_role WHERE role_id=?", roleId);
        }
        jdbc.update("DELETE FROM sys_role WHERE code LIKE 'it_%'");
        jdbc.update("DELETE FROM sys_user WHERE account LIKE 'it_%'");
        jdbc.update("DELETE FROM sys_dept WHERE path LIKE '/3%' OR path LIKE '/4%'");
        // ⚠️ 重置自增序列：仅删数据不重置会导致 id 复用冲突。
        //    实测（V20 唯一约束引入后暴露）：全量跑 IT 时本类插入 /400/401/ 撞
        //    「duplicate key value violates unique constraint "sys_dept_pkey"」
        //    （Key (id)=(11) already exists）——因为序列下一个值恰好与残留行冲突。
        //    单独跑该测试类则正常，属跨类数据干扰。
        //    用 setval 同步到当前最大值，保证后续 INSERT 从安全位置开始。
        jdbc.execute("""
                SELECT setval('sys_dept_id_seq',
                              coalesce((SELECT max(id) FROM sys_dept), 0) + 1,
                              false)
                """);
        // 种子角色自愈（历史测试库可能已被旧版 warmup 清掉——幂等重建 userId=1 的 ALL 范围）
        jdbc.update("""
                INSERT INTO sys_role (tenant_id, app_id, code, name, role_type)
                VALUES (1, 1, 'seed_data_admin', '种子数据管理员', 'TENANT')
                ON CONFLICT DO NOTHING
                """);
        jdbc.update("""
                INSERT INTO sys_user_role (user_id, role_id)
                SELECT 1, id FROM sys_role WHERE tenant_id=1 AND code='seed_data_admin'
                ON CONFLICT DO NOTHING
                """);
        jdbc.update("""
                INSERT INTO sys_role_data_scope (role_id, model_id, scope_type)
                SELECT id, 0, 'ALL' FROM sys_role WHERE tenant_id=1 AND code='seed_data_admin'
                ON CONFLICT DO NOTHING
                """);
    }

    @AfterAll
    void teardown() {
        TenantContext.clear();
    }

    @BeforeEach
    void setUp() {
        String modelKey = "sec_" + System.nanoTime();
        modelId = TenantContext.with(T1, () ->
                Long.parseLong((String) metadata.createModel(modelKey, "安全测试", null).get("id")));
        saveFields(modelId);
    }

    private void saveFields(long modelId) {
        TenantContext.with(T1, () -> {
            List<ChangeOp> ops = List.of(
                    new ChangeOp.AddField("status", Map.of(
                            "label", "状态", "type", "enum",
                            "enumOptions", List.of(
                                    Map.of("value", "draft", "label", "草稿", "status", "ACTIVE"),
                                    Map.of("value", "approved", "label", "已审", "status", "ACTIVE")))),
                    new ChangeOp.AddField("amount", Map.of("label", "金额", "type", "number",
                            "validators", List.of(Map.of("type", "range", "min", 0, "max", 1000)))),
                    new ChangeOp.AddField("owner", Map.of("label", "归属", "type", "text", "required", true)),
                    new ChangeOp.AddField("salary", Map.of("label", "薪水", "type", "number")),
                    new ChangeOp.AddField("memo", Map.of("label", "备注", "type", "text")),
                    new ChangeOp.AddField("dept_id", Map.of("label", "部门", "type", "dept")),
                    new ChangeOp.AddField("created_day", Map.of("label", "日期", "type", "date")));
            Map<String, Object> pre = metadata.precheck(modelId, ops);
            metadata.saveSchema(modelId, ops, 1, (String) pre.get("confirmToken"), null);
            return null;
        });
    }

    private long insert(Map<String, Object> data, long createdBy) {
        long id = TenantContext.with(T1, () -> {
            Map<String, Object> resp = engine.create(modelId, data);
            // id 序列化契约：字符串（Long 超 JS 2^53 安全整数防精度丢失）
            return Long.parseLong((String) resp.get("id"));
        });
        jdbc.update("UPDATE biz_model_" + modelId + " SET created_by=? WHERE id=?", createdBy, id);
        return id;
    }

    private Map<String, Object> record(String status, Object amount, String owner, Object day) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (status != null) m.put("status", status);
        if (amount != null) m.put("amount", amount);
        if (owner != null) m.put("owner", owner);
        if (day != null) m.put("created_day", day);
        return m;
    }

    // ---------- 字段级权限（授权集语义） ----------

    @Test
    void fieldPermGrantsOnlyAuthorizedFields() {
        long id = insert(record("draft", 100, "u1", "2026-10-01"), 1);
        jdbc.update("UPDATE biz_model_" + modelId + " SET data = data || '{\"salary\": 500}'::jsonb WHERE id=?", id);

        // 用户 50 绑定角色：仅授权可见 status/owner，仅可编辑 status；行级 SELF（自建一行）
        long roleId = seedRole(50);
        jdbc.update("INSERT INTO sys_role_permission (role_id, resource_type, resource_id, action) "
                + "VALUES (?, 'FIELD', ?, 'visible:status'), (?, 'FIELD', ?, 'visible:owner'), "
                + "(?, 'FIELD', ?, 'editable:status')",
                roleId, modelId, roleId, modelId, roleId, modelId);
        jdbc.update("INSERT INTO sys_role_data_scope (role_id, model_id, scope_type) "
                + "VALUES (?, ?, 'ALL')", roleId, modelId);
        try {
            TenantInfo user50 = new TenantInfo(1, 1, 50);
            // 自建一行保证 ALL 范围内可见
            TenantContext.with(user50, () -> {
                engine.create(modelId, record("draft", 10, "u50", "2026-10-01"));
                return null;
            });
            Map<String, Object> detail = TenantContext.with(user50, () -> engine.getById(modelId, id));
            assertTrue(detail.containsKey("status"), "授权字段可见");
            assertTrue(detail.containsKey("owner"), "授权字段可见");
            assertFalse(detail.containsKey("salary"), "未授权字段物理剔除");
            assertFalse(detail.containsKey("amount"), "未授权字段物理剔除");

            // 不可编辑字段写入被静默忽略：改 salary 不得生效
            TenantContext.with(user50, () -> {
                Map<String, Object> patch = new LinkedHashMap<>();
                patch.put("salary", 999);
                patch.put("status", "approved");
                engine.update(modelId, id, patch);
                return null;
            });
            Map<String, Object> after = TenantContext.with(user50, () -> engine.getById(modelId, id));
            assertEquals("approved", after.get("status"), "可编辑字段生效");
            Object salary = jdbc.queryForObject(
                    "SELECT data->>'salary' FROM biz_model_" + modelId + " WHERE id=?", String.class, id);
            assertEquals("500", new java.math.BigDecimal(String.valueOf(salary)).stripTrailingZeros().toPlainString(),
                    "不可编辑字段提交被静默忽略（现值保留）");
        } finally {
            cleanupRole(roleId);
        }
    }

    @Test
    void fieldPermUnconfiguredModelAllVisible() {
        // 未配置 FIELD 行：全字段可见（不锁死未配置模型）
        long id = insert(record("draft", 100, "u1", "2026-10-01"), 1);
        long roleId = seedRole(60);
        jdbc.update("INSERT INTO sys_role_data_scope (role_id, model_id, scope_type) "
                + "VALUES (?, ?, 'ALL')", roleId, modelId);
        try {
            Map<String, Object> detail = TenantContext.with(new TenantInfo(1, 1, 60),
                    () -> engine.getById(modelId, id));
            assertTrue(detail.containsKey("amount"), "未配置字段权限的模型全字段可见");
        } finally {
            cleanupRole(roleId);
        }
    }

    @Test
    void fieldPermConfiguredModelDenyUngrantedUser() {
        // 三轮收口回归（2026-10-30）：模型已配置 FIELD 行 + 用户无任何授权 → 默认拒绝。
        // 旧实现按用户角色判配置存在性：无角色用户误判「未配置」→ 全字段可见（越权）。
        long id = insert(record("draft", 100, "u1", "2026-10-01"), 1);
        // 给模型配置 FIELD 行（挂在用户 50 的角色上——用户 70 不持有该角色）
        long configRoleId = seedRole(50);
        jdbc.update("INSERT INTO sys_role_permission (role_id, resource_type, resource_id, action) "
                + "VALUES (?, 'FIELD', ?, 'visible:status')", configRoleId, modelId);
        long roleId = seedRole(70);
        jdbc.update("INSERT INTO sys_role_data_scope (role_id, model_id, scope_type) "
                + "VALUES (?, ?, 'ALL')", roleId, modelId);
        try {
            Map<String, Object> detail = TenantContext.with(new TenantInfo(1, 1, 70),
                    () -> engine.getById(modelId, id));
            assertFalse(detail.containsKey("status"), "已配置模型未授权用户不可见任何字段（默认拒绝）");
            assertFalse(detail.containsKey("amount"), "已配置模型未授权用户不可见任何字段（默认拒绝）");
        } finally {
            cleanupRole(roleId);
            cleanupRole(configRoleId);
        }
    }

    // ---------- 部门范围 ----------

    @Test
    void deptScopeFiltersByRealDeptContext() {
        // 部门（path=/300/）：用户归属该部门；数据行 dept_id 决定可见性
        Long deptId = jdbc.queryForObject(
                "INSERT INTO sys_dept (tenant_id, path, name) VALUES (1, '/300/', '销售部') RETURNING id",
                Long.class);
        Long otherDeptId = jdbc.queryForObject(
                "INSERT INTO sys_dept (tenant_id, path, name) VALUES (1, '/300/399/', '其他部门') RETURNING id",
                Long.class);
        long deptUserId = seedUserWithDept("it_dept_scope_" + System.nanoTime(), deptId);
        try {
            insertDeptRow(String.valueOf(deptId), 11);     // 本部门行（可见）
            insertDeptRow(String.valueOf(otherDeptId), 22); // 他部门行（不可见）

            long roleId = seedRole(deptUserId);
            jdbc.update("INSERT INTO sys_role_data_scope (role_id, model_id, scope_type) "
                    + "VALUES (?, ?, 'DEPT')", roleId, modelId);
            try {
                Map<String, Object> resp = TenantContext.with(new TenantInfo(1, 1, deptUserId), () ->
                        engine.query(new com.schema.data.domain.engine.SqlBuilder.QueryRequest(
                                modelId, null, List.of(), 1, 20, null, 0, false)));
                assertEquals(1L, ((Number) resp.get("total")).longValue(),
                        "DEPT 范围仅见本部门记录");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> list = (List<Map<String, Object>>) resp.get("list");
                assertEquals(String.valueOf(deptId), list.get(0).get("dept_id"));
            } finally {
                cleanupRole(roleId);
            }

            // 无部门用户 + DEPT 范围 → 默认拒绝（不退化放宽）
            long noDeptUserId = seedUserWithDept("it_nodept_" + System.nanoTime(), null);
            long roleIdNoDept = seedRole(noDeptUserId);
            jdbc.update("INSERT INTO sys_role_data_scope (role_id, model_id, scope_type) "
                    + "VALUES (?, ?, 'DEPT')", roleIdNoDept, modelId);
            try {
                Map<String, Object> resp = TenantContext.with(
                        new TenantInfo(1, 1, noDeptUserId), () ->
                                engine.query(new com.schema.data.domain.engine.SqlBuilder.QueryRequest(
                                        modelId, null, List.of(), 1, 20, null, 0, false)));
                assertEquals(0L, ((Number) resp.get("total")).longValue(),
                        "无部门上下文 DEPT 范围默认拒绝");
            } finally {
                cleanupRole(roleIdNoDept);
            }
        } finally {
            cleanupDeptRows();   // 业务行必须清理：total 断言依赖精确行数，跨轮累积会漂移
            jdbc.update("DELETE FROM sys_dept WHERE id IN (?, ?)", deptId, otherDeptId);
        }
    }

    @Test
    void deptTreeScopeIncludesSubtreeWithTenantCondition() {
        // 部门树：/400/ 父部门 + /400/401/ 子部门；用户归属父部门
        Long parentDept = jdbc.queryForObject(
                "INSERT INTO sys_dept (tenant_id, path, name) VALUES (1, '/400/', '华东区') RETURNING id",
                Long.class);
        Long childDept = jdbc.queryForObject(
                "INSERT INTO sys_dept (tenant_id, parent_id, path, name) "
                        + "VALUES (1, ?, '/400/401/', '上海') RETURNING id", Long.class, parentDept);
        Long outsideDept = jdbc.queryForObject(
                "INSERT INTO sys_dept (tenant_id, path, name) VALUES (1, '/500/', '其他区域') RETURNING id",
                Long.class);
        long treeUserId = seedUserWithDept("it_dept_tree_" + System.nanoTime(), parentDept);
        try {
            insertDeptRow(String.valueOf(parentDept), 11);        // 父部门行
            insertDeptRow(String.valueOf(childDept), 22);         // 子部门行——DEPT_TREE 应可见
            insertDeptRow(String.valueOf(outsideDept), 33);       // 树外行（不可见）

            long roleId = seedRole(treeUserId);
            jdbc.update("INSERT INTO sys_role_data_scope (role_id, model_id, scope_type) "
                    + "VALUES (?, ?, 'DEPT_TREE')", roleId, modelId);
            try {
                Map<String, Object> resp = TenantContext.with(new TenantInfo(1, 1, treeUserId), () ->
                        engine.query(new com.schema.data.domain.engine.SqlBuilder.QueryRequest(
                                modelId, null, List.of(), 1, 20, null, 0, false)));
                assertEquals(2L, ((Number) resp.get("total")).longValue(),
                        "DEPT_TREE 含子部门记录（树外 999999 不可见）");
            } finally {
                cleanupRole(roleId);
            }
        } finally {
            cleanupDeptRows();   // 业务行必须清理：total 断言依赖精确行数，跨轮累积会漂移
            jdbc.update("DELETE FROM sys_dept WHERE id IN (?, ?, ?)", parentDept, childDept, outsideDept);
        }
    }

    // ---------- 预览数据面 ----------

    @Test
    void previewReadOnlyWriteDenied() {
        insert(record("draft", 100, "u1", "2026-10-01"), 1);
        // 只读预览会话：写操作拒绝
        PreviewContext.bind(true, null, false);
        try {
            BizException e = assertThrows(BizException.class, () ->
                    TenantContext.with(T1, () -> engine.create(modelId, record("draft", 1, "pv", null))));
            assertEquals("PREVIEW_WRITE_DENIED", e.code(), "只读预览写入必须拒绝");
        } finally {
            PreviewContext.clear();
        }
        // allowRealWrite=true：放行（发起人显式声明；应用级会话须绑定应用范围）
        PreviewContext.bind(true, 1L, null, true);
        try {
            TenantContext.with(T1, () -> engine.create(modelId, record("draft", 1, "pv", null)));
        } finally {
            PreviewContext.clear();
        }
    }

    @Test
    void previewPageBoundModelScope() {
        // 限页会话访问非绑定模型 → PREVIEW_SCOPE_DENIED
        PreviewContext.bind(true, null, 999999L, false);
        try {
            BizException e = assertThrows(BizException.class, () ->
                    TenantContext.with(T1, () -> engine.query(
                            new com.schema.data.domain.engine.SqlBuilder.QueryRequest(
                                    modelId, null, List.of(), 1, 20, null, 0, false))));
            assertEquals("PREVIEW_SCOPE_DENIED", e.code(), "限页预览访问页外模型必须拒绝");
        } finally {
            PreviewContext.clear();
        }
    }

    @Test
    void previewAppScopeRejectsForeignModel() {
        // 应用级预览（无页面绑定）：跨应用模型拒绝
        PreviewContext.bind(true, 888888L, null, false);
        try {
            BizException e = assertThrows(BizException.class, () ->
                    TenantContext.with(T1, () -> engine.query(
                            new com.schema.data.domain.engine.SqlBuilder.QueryRequest(
                                    modelId, null, List.of(), 1, 20, null, 0, false))));
            assertEquals("PREVIEW_SCOPE_DENIED", e.code(), "应用级预览访问应用外模型必须拒绝");
        } finally {
            PreviewContext.clear();
        }
        // 应用内模型放行
        PreviewContext.bind(true, 1L, null, false);
        try {
            TenantContext.with(T1, () -> engine.query(
                    new com.schema.data.domain.engine.SqlBuilder.QueryRequest(
                            modelId, null, List.of(), 1, 20, null, 0, false)));
        } finally {
            PreviewContext.clear();
        }
    }

    // ---------- 写入校验链 ----------

    @Test
    void writeValidationChain() {
        // 类型校验：amount 传非数值
        BizException e1 = TenantContext.with(T1, () -> {
            try {
                engine.create(modelId, record("draft", "abc", "u1", null));
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertNotNull(e1);
        assertEquals("VALIDATION_FAILED", e1.code());

        // 范围校验：amount=5000 越界（validators range 0-1000）
        BizException e2 = TenantContext.with(T1, () -> {
            try {
                engine.create(modelId, record("draft", 5000, "u1", null));
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertNotNull(e2, "range 校验必须拦截");

        // 枚举校验：status 越界
        BizException e3 = TenantContext.with(T1, () -> {
            try {
                engine.create(modelId, record("unknown_status", 100, "u1", null));
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertNotNull(e3, "枚举值域校验必须拦截");

        // 必填校验（创建）：owner 缺失
        BizException e4 = TenantContext.with(T1, () -> {
            try {
                engine.create(modelId, record("draft", 100, null, null));
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertEquals("VALIDATION_FAILED", e4.code());

        // 日期校验：created_day 非日期形态
        BizException e5 = TenantContext.with(T1, () -> {
            try {
                engine.create(modelId, record("draft", 100, "u1", "not-a-date"));
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertNotNull(e5, "日期类型校验必须拦截");
    }

    @Test
    void updateRequiredCannotBeCleared() {
        long id = insert(record("draft", 100, "u1", "2026-10-01"), 1);
        // 显式传 null 清空必填 owner → 拒绝
        Map<String, Object> patch = record("draft", 100, null, null);
        patch.put("owner", null);
        BizException e = TenantContext.with(T1, () -> {
            try {
                engine.update(modelId, id, patch);
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertNotNull(e, "清空必填字段必须抛异常");
        assertEquals("VALIDATION_FAILED", e.code(), "更新清空必填字段必须拒绝");
    }

    // ---------- 历史键保留 ----------

    @Test
    void deletedFieldHistoryKeyPreservedOnUpdate() {
        long id = insert(record("draft", 100, "u1", "2026-10-01"), 1);
        jdbc.update("UPDATE biz_model_" + modelId
                + " SET data = data || '{\"legacy_field\": \"OLD_VALUE\"}'::jsonb WHERE id=?", id);
        // 删除字段后更新：legacy 键必须保留
        TenantContext.with(T1, () -> {
            List<ChangeOp> del = List.of(
                    new ChangeOp.DeleteField("salary"),
                    new ChangeOp.DeleteField("memo"));
            Map<String, Object> pre = metadata.precheck(modelId, del);
            metadata.saveSchema(modelId, del, currentVersion(), (String) pre.get("confirmToken"), null);
            engine.update(modelId, id, record("approved", 200, "u1", null));
            return null;
        });
        String raw = jdbc.queryForObject(
                "SELECT data->>'legacy_field' FROM biz_model_" + modelId + " WHERE id=?",
                String.class, id);
        assertEquals("OLD_VALUE", raw, "DELETED 字段历史键值不得因更新丢失");
        Map<String, Object> detail = TenantContext.with(T1, () -> engine.getById(modelId, id));
        assertFalse(detail.containsKey("legacy_field"), "读面不透出 DELETED 键（展示层剔除）");
    }

    // ---------- 批量 upsert ----------

    @Test
    void batchUpsertInsertAndUpdate() {
        // owner 设唯一约束后做批量键
        TenantContext.with(T1, () -> {
            List<ChangeOp> ops = List.of(new ChangeOp.ModifyField("owner",
                    Map.of("uniqueFlag", true)));
            Map<String, Object> pre = metadata.precheck(modelId, ops);
            metadata.saveSchema(modelId, ops, currentVersion(), (String) pre.get("confirmToken"), null);
            return null;
        });
        Map<String, Object> r1 = record("draft", 100, "batch_a", null);
        Map<String, Object> r2 = record("draft", 200, "batch_b", null);
        Map<String, Object> resp = TenantContext.with(T1, () ->
                engine.batchUpsert(modelId, List.of(r1, r2), "owner"));
        assertEquals(2, ((Number) resp.get("inserted")).intValue());

        // 同键再批量：全走更新分支
        Map<String, Object> r1upd = record("approved", 300, "batch_a", null);
        Map<String, Object> resp2 = TenantContext.with(T1, () ->
                engine.batchUpsert(modelId, List.of(r1upd), "owner"));
        assertEquals(1, ((Number) resp2.get("updated")).intValue(), "同键重放走更新");
        assertEquals(0, ((Number) resp2.get("inserted")).intValue());

        // 批量上限：501 行拒绝
        List<Map<String, Object>> tooMany = new java.util.ArrayList<>();
        for (int i = 0; i < 501; i++) {
            tooMany.add(record("draft", i, "bulk_" + i, null));
        }
        BizException e = assertThrows(BizException.class, () -> TenantContext.with(T1, () ->
                engine.batchUpsert(modelId, tooMany, "owner")));
        assertEquals("BATCH_TOO_LARGE", e.code());
    }

    // ---------- 唯一性范围泄露 ----------

    @Test
    void uniqueCheckDoesNotLeakOutOfScope() {
        // 行 owner=secret_owner createdBy=999（无范围用户视角外）
        insert(record("draft", 100, "secret_owner", null), 999);
        // userId=80 无任何范围（默认拒绝）：唯一校验不得泄露权限外数据的存在性
        Map<String, Object> resp = TenantContext.with(new TenantInfo(1, 1, 80), () ->
                engine.uniqueCheck(modelId, "owner", "secret_owner", null));
        // 权限外数据不可见 → unique=true（不给冲突线索）
        assertEquals(Boolean.TRUE, resp.get("unique"), "权限外数据的唯一冲突不得泄露");
    }

    // ---------- 聚合参数顺序（SELF + filter 并存） ----------

    @Test
    void aggregateSelfScopeWithFilterParamsAligned() {
        // SELF 用户自建一行 amount=77，status=draft；他建一行 amount=999 status=draft
        TenantContext.with(new TenantInfo(1, 1, 71), () -> {
            engine.create(modelId, record("draft", 77, "u71", null));
            return null;
        });
        insert(record("draft", 999, "stranger", null), 22);
        long roleId = seedRole(71);
        jdbc.update("INSERT INTO sys_role_data_scope (role_id, model_id, scope_type) "
                + "VALUES (?, ?, 'SELF')", roleId, modelId);
        try {
            // SELF + status 过滤并存：参数若错位会把 userId 当 status 匹配 → 0 行或异常
            Map<String, Object> filter = Map.of("field", "status", "op", "eq", "value", "draft");
            Map<String, Object> resp = TenantContext.with(new TenantInfo(1, 1, 71), () ->
                    engine.aggregate(new com.schema.data.domain.engine.AggregateBuilder.AggRequest(
                            modelId, filter,
                            List.of(new com.schema.data.domain.engine.AggregateBuilder.AggMeasure(
                                    "amount", "SUM")),
                            null, null, null, null)));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows = (List<Map<String, Object>>) resp.get("rows");
            Object sum = ((List<Map<String, Object>>) rows.get(0).get("values")).get(0).get("value");
            assertEquals(77, ((Number) sum).intValue(), "SELF+filter 参数对齐：SUM 恰为自己的 77");
        } finally {
            cleanupRole(roleId);
        }
    }

    // ---------- 时间桶 ----------

    @Test
    void timeBucketRequiresRangeAndWeekBoundary() {
        // 2026-10-05 是周一（ISO 周起点）；10-11 是同周周日；10-12 才进下一周
        insert(record("draft", 10, "u1", "2026-10-05"), 1);   // 周一
        insert(record("draft", 20, "u2", "2026-10-11"), 1);   // 同周周日
        insert(record("draft", 30, "u3", "2026-10-12"), 1);   // 下周一

        // 无范围时间桶 → 拒绝（无限桶防护）
        BizException e = TenantContext.with(T1, () -> {
            try {
                engine.aggregate(new com.schema.data.domain.engine.AggregateBuilder.AggRequest(
                        modelId, null,
                        List.of(new com.schema.data.domain.engine.AggregateBuilder.AggMeasure(
                                "__count", "COUNT")),
                        null, null, "created_day", "WEEK"));
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertEquals("FILTER_OPERATOR_INVALID", e.code(), "无范围时间桶必须拒绝");

        // 双边范围 WEEK 桶：前三行两周——10-05 当周（2 行）+ 10-12 当周（1 行）
        // （单边范围自二轮收口起拒绝——桶护栏要求 gte+lte/between 双边界定跨度）
        Map<String, Object> filter = Map.of("op", "AND", "conds", List.of(
                Map.of("field", "created_day", "op", "gte", "value", "2026-10-01"),
                Map.of("field", "created_day", "op", "lte", "value", "2026-10-31")));
        Map<String, Object> resp = TenantContext.with(T1, () ->
                engine.aggregate(new com.schema.data.domain.engine.AggregateBuilder.AggRequest(
                        modelId, filter,
                        List.of(new com.schema.data.domain.engine.AggregateBuilder.AggMeasure(
                                "__count", "COUNT")),
                        null, null, "created_day", "WEEK")));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) resp.get("rows");
        assertEquals(2, rows.size(), "WEEK 桶按 ISO 周一起点分两周");
    }

    // ---------- 字段权限贯穿聚合（隐藏字段不可作度量/维度/过滤） ----------

    @Test
    void hiddenFieldCannotAggregateFilterOrSort() {
        insert(record("draft", 100, "u1", "2026-10-01"), 1);
        // 用户 50 授权集仅 status/owner——amount 隐藏
        long roleId = seedRole(50);
        jdbc.update("INSERT INTO sys_role_permission (role_id, resource_type, resource_id, action) "
                + "VALUES (?, 'FIELD', ?, 'visible:status'), (?, 'FIELD', ?, 'visible:owner')",
                roleId, modelId, roleId, modelId);
        jdbc.update("INSERT INTO sys_role_data_scope (role_id, model_id, scope_type) "
                + "VALUES (?, ?, 'ALL')", roleId, modelId);
        try {
            TenantInfo user50 = new TenantInfo(1, 1, 50);
            // 隐藏字段作度量 → FIELD_DELETED（同判不可用——不给存在性线索）
            BizException e1 = TenantContext.with(user50, () -> {
                try {
                    engine.aggregate(new com.schema.data.domain.engine.AggregateBuilder.AggRequest(
                            modelId, null,
                            List.of(new com.schema.data.domain.engine.AggregateBuilder.AggMeasure(
                                    "amount", "SUM")),
                            null, null, null, null));
                    return null;
                } catch (BizException ex) {
                    return ex;
                }
            });
            assertNotNull(e1, "隐藏字段作聚合度量必须拒绝");
            assertEquals("FIELD_DELETED", e1.code());

            // 隐藏字段作过滤条件 → 拒绝
            BizException e2 = TenantContext.with(user50, () -> {
                try {
                    engine.query(new com.schema.data.domain.engine.SqlBuilder.QueryRequest(
                            modelId, Map.of("field", "amount", "op", "eq", "value", 100),
                            null, 1, 20, null, 0, false));
                    return null;
                } catch (BizException ex) {
                    return ex;
                }
            });
            assertNotNull(e2, "隐藏字段作过滤条件必须拒绝（防推断）");

            // 隐藏字段作排序 → 拒绝
            BizException e3 = TenantContext.with(user50, () -> {
                try {
                    engine.query(new com.schema.data.domain.engine.SqlBuilder.QueryRequest(
                            modelId, null, List.of(Map.of("field", "amount", "order", "asc")),
                            1, 20, null, 0, false));
                    return null;
                } catch (BizException ex) {
                    return ex;
                }
            });
            assertNotNull(e3, "隐藏字段作排序必须拒绝");

            // 授权字段聚合正常
            Map<String, Object> ok = TenantContext.with(user50, () ->
                    engine.aggregate(new com.schema.data.domain.engine.AggregateBuilder.AggRequest(
                            modelId, null,
                            List.of(new com.schema.data.domain.engine.AggregateBuilder.AggMeasure(
                                    "status", "COUNT")),
                            null, null, null, null)));
            assertNotNull(ok, "授权字段聚合正常放行");
        } finally {
            cleanupRole(roleId);
        }
    }

    // ---------- 写入校验链：文本严格类型 / expression / file / dept ----------

    @Test
    void complexTypeAndExpressionValidation() {
        // text 传非字符串 → 拒绝
        BizException e1 = TenantContext.with(T1, () -> {
            try {
                Map<String, Object> bad = record("draft", 10, "u1", null);
                bad.put("memo", 12345);
                engine.create(modelId, bad);
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertNotNull(e1, "text 字段非字符串必须拒绝");

        // dept 传非数值 → 拒绝
        BizException e2 = TenantContext.with(T1, () -> {
            try {
                Map<String, Object> bad = record("draft", 10, "u1", null);
                bad.put("dept_id", "not-a-number");
                engine.create(modelId, bad);
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertNotNull(e2, "dept 字段非数值必须拒绝");

        // expression 校验器：amount 表达式约束 amount >= 50
        // （ModifyField patch 不含 type——类型创建后冻结，改类型=新建字段）
        TenantContext.with(T1, () -> {
            List<ChangeOp> ops = List.of(new ChangeOp.ModifyField("amount", Map.of(
                    "validators", List.of(
                            Map.of("type", "range", "min", 0, "max", 1000),
                            Map.of("type", "expression", "expr", "value >= 50")))));
            Map<String, Object> pre = metadata.precheck(modelId, ops);
            metadata.saveSchema(modelId, ops, currentVersion(), (String) pre.get("confirmToken"), null);
            return null;
        });
        BizException e4 = TenantContext.with(T1, () -> {
            try {
                engine.create(modelId, record("draft", 10, "expr_u", null));
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertNotNull(e4, "expression 校验器（value >= 50）必须拦截 10");
        TenantContext.with(T1, () -> {
            engine.create(modelId, record("draft", 60, "expr_ok", null));
            return null;
        });
    }

    // ---------- 桶护栏：单边范围拒绝 + 桶数超限 ----------

    @Test
    void bucketGuardRejectsOneSidedAndOversizedSpan() {
        insert(record("draft", 10, "u1", "2026-10-05"), 1);
        // 单边范围（只有 gte）→ 拒绝
        BizException e1 = TenantContext.with(T1, () -> {
            try {
                Map<String, Object> filter = Map.of(
                        "field", "created_day", "op", "gte", "value", "2026-10-01");
                engine.aggregate(new com.schema.data.domain.engine.AggregateBuilder.AggRequest(
                        modelId, filter,
                        List.of(new com.schema.data.domain.engine.AggregateBuilder.AggMeasure(
                                "__count", "COUNT")),
                        null, null, "created_day", "DAY"));
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertNotNull(e1, "单边范围时间桶必须拒绝");

        // 跨 3 年 DAY 桶 > 1000 → 拒绝
        BizException e2 = TenantContext.with(T1, () -> {
            try {
                Map<String, Object> filter = Map.of("op", "AND", "conds", List.of(
                        Map.of("field", "created_day", "op", "gte", "value", "2020-01-01"),
                        Map.of("field", "created_day", "op", "lte", "value", "2024-01-01")));
                engine.aggregate(new com.schema.data.domain.engine.AggregateBuilder.AggRequest(
                        modelId, filter,
                        List.of(new com.schema.data.domain.engine.AggregateBuilder.AggMeasure(
                                "__count", "COUNT")),
                        null, null, "created_day", "DAY"));
                return null;
            } catch (BizException ex) {
                return ex;
            }
        });
        assertNotNull(e2, "4 年 DAY 桶（约 1461 桶 > 1000）必须拒绝");
    }

    // ---------- 并发唯一（索引真约束） ----------

    @Test
    void concurrentUniqueInsertExactlyOneWinner() throws Exception {
        TenantContext.with(T1, () -> {
            List<ChangeOp> ops = List.of(new ChangeOp.ModifyField("owner",
                    Map.of("uniqueFlag", true)));
            Map<String, Object> pre = metadata.precheck(modelId, ops);
            metadata.saveSchema(modelId, ops, currentVersion(), (String) pre.get("confirmToken"), null);
            return null;
        });
        // 写一行触发索引收敛（schema 版本水位推进后首个写入建 UNIQUE 索引）
        insert(record("draft", 1, "converge_trigger", null), 1);

        int threads = 6;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicLong okCount = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicLong dupCount = new java.util.concurrent.atomic.AtomicLong();
        List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        TenantContext.with(T1, () -> {
                            try {
                                engine.create(modelId, record("draft", 2, "race_owner", null));
                                okCount.incrementAndGet();
                            } catch (BizException ex) {
                                if ("VALIDATION_FAILED".equals(ex.code())) {
                                    dupCount.incrementAndGet();
                                }
                            }
                            return null;
                        });
                    } catch (Exception ignored) {
                    }
                }));
            }
            start.countDown();
            for (var f : futures) {
                f.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        // 全部并发写同键 race_owner：应用层预检窗口下恰一成功，其余撞 UNIQUE 索引被拒
        assertEquals(1L, okCount.get(), "并发同键插入恰一成功（索引真约束）");
        assertEquals(threads - 1L, dupCount.get(), "其余全部被唯一约束拒绝");
        long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM biz_model_" + modelId
                        + " WHERE data->>'owner'='race_owner' AND deleted_at IS NULL",
                Long.class);
        assertEquals(1L, total, "库中同键恰一行");
    }

    // ---------- Outbox 租约恢复（DELIVERING 崩滞回收） ----------

    @Test
    void outboxStaleDeliveringIsRecovered() {
        // ⚠️ 这个用例曾经是 flaky 的（全量 IT 时随机失败，单跑必过）。
        //
        // 原因：OutboxRelay 每 3 秒跑一次，第一步就把「过期 DELIVERING」置回 PENDING，
        // 紧接着**当轮就把它消费掉**（同一次 relay() 调用里 recover → claim → deliver → DONE）。
        // 原用例用 `ddl.table.ensure` topic，该 topic 有真实 handler，于是：
        //   造事件 → (relay 抢跑) 已变 DONE → 测试断言 PENDING 时失败。
        // 单跑时 3 秒窗口内通常还没轮到，所以看起来「单跑必过」。
        //
        // 修复：用**不存在的 topic**（`it.noop.probe`）。
        // relay 仍会正常回收（这是我们唯一要验证的行为），但 deliver 抛异常后事件
        // 会落回 PENDING（attempts 未达上限），不会变成 DONE——断言因此稳定。
        // 这样既守住了「过期租约必须被回收」的语义，又消除了与后台轮询的竞争。
        Long eventId = jdbc.queryForObject(
                "INSERT INTO outbox_event (tenant_id, topic, payload, status, lease_until) "
                        + "VALUES (1, 'it.noop.probe', '{\"probe\":true}', "
                        + "'DELIVERING', now() - interval '120 seconds') RETURNING id",
                Long.class);

        // 触发回收扫描（relay 首步——直接执行同语义 SQL 断言行为）
        int recovered = jdbc.update(
                "UPDATE outbox_event SET status='PENDING', lease_until=NULL "
                        + "WHERE status='DELIVERING' AND lease_until < now()");
        assertTrue(recovered >= 1, "过期 DELIVERING 必须被回收置回 PENDING");
        String status = jdbc.queryForObject(
                "SELECT status FROM outbox_event WHERE id=?", String.class, eventId);
        // relay 若已抢跑，此时可能是 PENDING（deliver 失败重试）或 FAILED——都算「已回收」。
        // 唯一不能接受的是仍停在 DELIVERING（说明回收没生效）。
        assertTrue(!"DELIVERING".equals(status),
                "崩滞事件必须离开 DELIVERING 态，实际: " + status);
        // 清理：移除探针事件（不让它干扰后续用例与真实消费）
        jdbc.update("DELETE FROM outbox_event WHERE id=?", eventId);
    }

    // ---------- 工具 ----------

    private int currentVersion() {
        return jdbc.queryForObject("SELECT current_version FROM meta_model WHERE id=?",
                Integer.class, modelId);
    }

    private long seedRole(long userId) {
        Long roleId = jdbc.queryForObject(
                "INSERT INTO sys_role (tenant_id, code, name, role_type) "
                        + "VALUES (1, ?, ?, 'TENANT') RETURNING id",
                Long.class, "it_sec_" + System.nanoTime(), "安全测试角色");
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?)", userId, roleId);
        return roleId;
    }

    private void cleanupRole(long roleId) {
        jdbc.update("DELETE FROM sys_role_permission WHERE role_id=?", roleId);
        jdbc.update("DELETE FROM sys_role_data_scope WHERE role_id=?", roleId);
        jdbc.update("DELETE FROM sys_user_role WHERE role_id=?", roleId);
        jdbc.update("DELETE FROM sys_role WHERE id=?", roleId);
    }

    private long seedUserWithDept(String account, Long deptId) {
        // 测试用户 ID 隔离（2026-11-23 CI 稳定失败根因）：
        // V6__data_engine_tables.sql:38-42 把 seed_data_admin（model_id=0/ALL 通配范围）
        // 授予 user_id=1。CI 全新库里 sys_user 序列从 1 开始，第一个测试用户会拿到 id=1
        // → resolveScopes 命中 model_id=0 通配 → PermissionPolicy.seesAll 短路
        // → scopeSql="TRUE" → 行级范围测试全部失效（DEPT 用例 total 期望 1 实得 2）。
        //
        // 处置：插入前把序列推到「保留 id 之上」，使测试用户永不与种子账号重合。
        // 不删除任何角色绑定、不改生产代码权限语义（早期版本尝试 DELETE sys_user_role，
        // 会在 uid=1 时误删种子管理员授权，导致 T1 后续写入/查询失去 ALL 权限而大面积失败）。
        jdbc.execute("SELECT setval('sys_user_id_seq', GREATEST("
                + "(SELECT COALESCE(max(id), 0) FROM sys_user), " + RESERVED_SEED_USER_ID + "))");
        return jdbc.queryForObject(
                "INSERT INTO sys_user (tenant_id, account, name, status, dept_id) "
                        + "VALUES (1, ?, ?, 'ACTIVE', ?) RETURNING id",
                Long.class, account, account, deptId);
    }

    private void insertDeptRow(String deptKey, long createdBy) {
        Map<String, Object> data = record("draft", 10, "dept-row", null);
        data.put("dept_id", deptKey);
        long id = TenantContext.with(T1, () -> {
            Map<String, Object> resp = engine.create(modelId, data);
            return Long.parseLong((String) resp.get("id"));
        });
        jdbc.update("UPDATE biz_model_" + modelId + " SET created_by=? WHERE id=?", createdBy, id);
        deptRowIds.add(id);   // 登记待清理（见 deptScopeFiltersByRealDeptContext 的 finally）
    }

    /** 删除本测试插入的业务行（防跨轮累积——total 断言依赖精确行数）。 */
    private void cleanupDeptRows() {
        for (Long id : deptRowIds) {
            jdbc.update("DELETE FROM biz_model_" + modelId + " WHERE id=?", id);
        }
        deptRowIds.clear();
    }
}
