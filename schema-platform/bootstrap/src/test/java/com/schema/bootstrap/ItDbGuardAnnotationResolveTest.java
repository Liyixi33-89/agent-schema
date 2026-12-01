package com.schema.bootstrap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 注解解析逻辑单测（2026-12-01，ItDbGuard 缺口 1/2 修复）。
 *
 * ## 为什么要单独测解析
 *
 * 修复的核心是「**不启动 Spring 就能知道目标库名**」——
 * 这样闸门能在 Flyway 之前拦下错误配置。
 * 解析器是纯字符串函数，可以脱离 Spring 直接测。
 */
class ItDbGuardAnnotationResolveTest {

    // ---------- 测试替身：带各种注解形态的假 IT 类 ----------

    @TestPropertySource(properties = {
            "spring.datasource.url=jdbc:postgresql://${IT_DB_HOST:localhost}:${IT_DB_PORT:5432}/${IT_DB_NAME:schema_dev}",
            "spring.datasource.username=${IT_DB_USER:schema_dev}"
    })
    static class WithTestPropertySourceIT { }

    @SpringBootTest(properties = {
            "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/schema_it"
    })
    static class WithSpringBootTestPropsIT { }

    @TestPropertySource(properties = "spring.datasource.url=jdbc:postgresql://host:5432/my_test")
    static class WithLiteralUrlIT { }

    /** 没有数据源注解，也没设 IT_DB_NAME → 应返回 null。 */
    static class PlainIT { }

    // ---------- 用例 ----------

    @Test
    @DisplayName("从 @TestPropertySource 解析（占位符带默认值）")
    void resolvesFromTestPropertySource() {
        String db = ItDbGuardExtension.resolveFromAnnotations(WithTestPropertySourceIT.class);
        // IT_DB_NAME 未设置时回落到 schema_dev
        String expected = System.getenv("IT_DB_NAME");
        if (expected == null || expected.isBlank()) expected = System.getProperty("IT_DB_NAME");
        if (expected == null || expected.isBlank()) expected = "schema_dev";
        assertEquals(expected, db,
                "占位符 ${IT_DB_NAME:schema_dev} 应展开为环境变量值或默认值");
    }

    @Test
    @DisplayName("从 @SpringBootTest(properties) 解析（字面量 URL）")
    void resolvesFromSpringBootTestProps() {
        String db = ItDbGuardExtension.resolveFromAnnotations(WithSpringBootTestPropsIT.class);
        assertEquals("schema_it", db);
    }

    @Test
    @DisplayName("字面量 URL 直接取库名")
    void resolvesLiteralUrl() {
        assertEquals("my_test", ItDbGuardExtension.resolveFromAnnotations(WithLiteralUrlIT.class));
    }

    @Test
    @DisplayName("无注解且无配置 → null（走告警路径，不误判）")
    void returnsNullWhenNothingDeclared() {
        // 确保不会因为环境里有 IT_DB_NAME 而误判
        String saved = System.getProperty("IT_DB_NAME");
        System.clearProperty("IT_DB_NAME");
        String savedEnv = System.getenv("IT_DB_NAME");   // 只读，无法清；用断言容错
        try {
            String db = ItDbGuardExtension.resolveFromAnnotations(PlainIT.class);
            if (savedEnv == null || savedEnv.isBlank()) {
                assertNull(db, "没有任何声明时应返回 null");
            }
        } finally {
            if (saved != null) System.setProperty("IT_DB_NAME", saved);
        }
    }

    // ---------- 占位符展开 ----------

    @Test
    @DisplayName("占位符展开：系统属性优先于默认值")
    void placeholderPrefersSystemProperty() {
        System.setProperty("TEST_PH_VAR", "from_sysprop");
        try {
            assertEquals("from_sysprop",
                    ItDbGuardExtension.expandPlaceholders("${TEST_PH_VAR:fallback}"));
        } finally {
            System.clearProperty("TEST_PH_VAR");
        }
    }

    @Test
    @DisplayName("占位符展开：缺失时用默认值")
    void placeholderUsesDefault() {
        System.clearProperty("TEST_PH_MISSING");
        assertEquals("fallback",
                ItDbGuardExtension.expandPlaceholders("${TEST_PH_MISSING:fallback}"));
    }

    @Test
    @DisplayName("占位符展开：无默认值且找不到 → 原样保留")
    void placeholderKeepsRawWhenUnresolvable() {
        System.clearProperty("TEST_PH_NONE");
        assertEquals("${TEST_PH_NONE}",
                ItDbGuardExtension.expandPlaceholders("${TEST_PH_NONE}"));
    }

    @Test
    @DisplayName("完整 URL 占位符展开")
    void expandsFullUrl() {
        System.setProperty("PH_HOST", "db.example.com");
        System.setProperty("PH_NAME", "schema_it");
        try {
            String url = ItDbGuardExtension.expandPlaceholders(
                    "jdbc:postgresql://${PH_HOST}:5432/${PH_NAME}");
            assertEquals("jdbc:postgresql://db.example.com:5432/schema_it", url);
        } finally {
            System.clearProperty("PH_HOST");
            System.clearProperty("PH_NAME");
        }
    }

    // ---------- 🔴 核心：解析结果能正确过闸 / 被拒 ----------

    @Test
    @DisplayName("🔴 解析出 schema_it → 过闸")
    void resolvedTestDbPassesGuard() {
        String db = ItDbGuardExtension.resolveFromAnnotations(WithSpringBootTestPropsIT.class);
        assertTrue(ItDbGuard.isDestructiveAllowed(db),
                "schema_it 应被允许（这是修复要保证的主路径）");
    }

    @Test
    @DisplayName("🔴 解析出 schema_dev → 被闸门拒绝（Flyway 前就能拦）")
    void resolvedDevDbRejected() {
        // 模拟「IT 误配到 schema_dev」——这是 2026-11-25 事故的形态
        System.clearProperty("IT_DB_NAME");
        if (System.getenv("IT_DB_NAME") == null) {
            String db = ItDbGuardExtension.resolveFromAnnotations(WithTestPropertySourceIT.class);
            assertEquals("schema_dev", db);
            assertTrue(!ItDbGuard.isDestructiveAllowed(db),
                    "schema_dev 必须被拒绝——这正是修复要提前拦住的场景");
        }
    }
}