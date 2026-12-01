package com.schema.bootstrap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型归属判定集成测试（2026-11-30 阶段 1 冻结）。
 *
 * ## 为什么要真连库测
 * 判定逻辑就是一条 EXISTS 子查询——单测 mock 掉 JDBC 等于没测 SQL。
 * 唯一能证明「孤儿模型被识别」的方式是：造一条真孤儿数据，看判定结果。
 *
 * ## 覆盖的五种形态
 * 1. 模型 + 应用都在   → 归属完好（不误伤正常模型）
 * 2. 模型在、应用软删   → 孤儿（本次事故形态：AppServiceIT 清 app 表后模型残留）
 * 3. 模型不存在        → 非完好
 * 4. 模型软删          → 非完好
 * 5. 跨租户            → 不可见
 */
@SpringBootTest(classes = com.schema.bootstrap.SchemaApplication.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        // 与其他 IT 保持同一套数据源占位符（隧道/CI 都能用）
        "spring.datasource.url=jdbc:postgresql://${IT_DB_HOST:localhost}:${IT_DB_PORT:5432}/${IT_DB_NAME:schema_dev}",
        "spring.datasource.username=${IT_DB_USER:schema_dev}",
        "spring.datasource.password=${IT_DB_PASS:schema_local_only}"
})
@ExtendWith(ItDbGuardCondition.class)
class ModelOwnershipAdapterIT {

    @Autowired
    private ModelOwnershipAdapter adapter;

    @Autowired
    private JdbcTemplate jdbc;

    private static final long TENANT = 1;

    @Test
    @DisplayName("模型与应用都在 → 归属完好（不误伤正常模型）")
    void intactWhenBothExist() {
        long appId = insertApp("OWN_OK_" + System.nanoTime());
        long modelId = insertModel(appId, "ownok_" + System.nanoTime());
        try {
            assertTrue(adapter.isModelOwnershipIntact(TENANT, modelId),
                    "正常模型的归属应判定为完好——否则冻结会误伤所有正常业务");
        } finally {
            jdbc.update("DELETE FROM meta_model WHERE id = ?", modelId);
            jdbc.update("DELETE FROM app WHERE id = ?", appId);
        }
    }

    @Test
    @DisplayName("🔴 模型在但应用软删 → 判定为孤儿（本次事故形态）")
    void orphanedWhenAppSoftDeleted() {
        long appId = insertApp("OWN_DEL_" + System.nanoTime());
        long modelId = insertModel(appId, "owndel_" + System.nanoTime());
        try {
            // 模拟 AppServiceIT 的行为：应用被删，模型残留
            jdbc.update("UPDATE app SET deleted_at = now() WHERE id = ?", appId);
            assertFalse(adapter.isModelOwnershipIntact(TENANT, modelId),
                    "应用软删后模型应判定为孤儿——这正是 2026-11-26 事故的形态");
        } finally {
            jdbc.update("DELETE FROM meta_model WHERE id = ?", modelId);
            jdbc.update("DELETE FROM app WHERE id = ?", appId);
        }
    }

    @Test
    @DisplayName("模型不存在 → 判定为非完好")
    void notIntactWhenModelMissing() {
        assertFalse(adapter.isModelOwnershipIntact(TENANT, 999_999_999L),
                "不存在的模型不应判定为归属完好");
    }

    @Test
    @DisplayName("模型软删 → 判定为非完好")
    void notIntactWhenModelSoftDeleted() {
        long appId = insertApp("OWN_MDEL_" + System.nanoTime());
        long modelId = insertModel(appId, "ownmdel_" + System.nanoTime());
        try {
            jdbc.update("UPDATE meta_model SET deleted_at = now() WHERE id = ?", modelId);
            assertFalse(adapter.isModelOwnershipIntact(TENANT, modelId));
        } finally {
            jdbc.update("DELETE FROM meta_model WHERE id = ?", modelId);
            jdbc.update("DELETE FROM app WHERE id = ?", appId);
        }
    }

    @Test
    @DisplayName("跨租户：他租户的模型在本租户下判定为非完好")
    void notIntactForOtherTenant() {
        long appId = insertApp("OWN_T2_" + System.nanoTime());
        long modelId = insertModel(appId, "ownt2_" + System.nanoTime());
        try {
            assertFalse(adapter.isModelOwnershipIntact(999L, modelId),
                    "他租户不应看到本租户模型的归属");
        } finally {
            jdbc.update("DELETE FROM meta_model WHERE id = ?", modelId);
            jdbc.update("DELETE FROM app WHERE id = ?", appId);
        }
    }

    // ---------- 夹具（只造/只删自己的数据，带条件）----------

    private long insertApp(String name) {
        Long id = jdbc.queryForObject(
                "INSERT INTO app (tenant_id, name, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, 'ACTIVE', 1, now(), now()) RETURNING id",
                Long.class, TENANT, name);
        return id == null ? -1 : id;
    }

    private long insertModel(long appId, String key) {
        Long id = jdbc.queryForObject(
                "INSERT INTO meta_model (tenant_id, app_id, model_key, name, status, "
                        + "current_version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'ACTIVE', 1, 1, now(), now()) RETURNING id",
                Long.class, TENANT, appId, key, "归属测试模型");
        return id == null ? -1 : id;
    }
}