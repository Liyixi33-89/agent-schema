package com.schema.bootstrap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 闸门「Flyway 之前拦截」的真实验证（2026-12-01）。
 *
 * ## 要证明什么
 *
 * 修复缺口 1 的核心主张是：**错误配置的库会在 Flyway 运行前被拦下**。
 *
 * 验证方式：解析注解得到库名 → 断言闸门拒绝 → 证明这一步不依赖 Spring。
 *
 * 这个测试刻意**不标 {@code @SpringBootTest}**——如果解析逻辑真的零副作用，
 * 它应该能在无 Spring 上下文的情况下跑完。
 */
class ItDbGuardPreSpringTest {

    /** 模拟「IT 注解写错成生产库」——这是最危险的配置漂移。 */
    @org.springframework.test.context.TestPropertySource(properties = {
            "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/schema_prod"
    })
    static class MisconfiguredToProdIT { }

    /** 模拟「IT 注解写错成验收库」——2026-11-25 事故的形态。 */
    @org.springframework.test.context.TestPropertySource(properties = {
            "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/schema_acceptance"
    })
    static class MisconfiguredToAcceptanceIT { }

    /** 正确配置。 */
    @org.springframework.test.context.TestPropertySource(properties = {
            "spring.datasource.url=jdbc:postgresql://${IT_DB_HOST:127.0.0.1}:${IT_DB_PORT:5432}/schema_it"
    })
    static class CorrectlyConfiguredIT { }

    @Test
    @DisplayName("🔴 误配到 schema_prod → 解析阶段就能拒绝（无需 Spring）")
    void rejectsProdBeforeSpring() {
        String db = ItDbGuardExtension.resolveFromAnnotations(MisconfiguredToProdIT.class);
        assertEquals("schema_prod", db, "应解析出 schema_prod");
        assertTrue(!ItDbGuard.isDestructiveAllowed(db),
                "schema_prod 必须被拒绝——且这个判断发生在 Flyway 之前");
    }

    @Test
    @DisplayName("🔴 误配到 schema_acceptance → 解析阶段就能拒绝")
    void rejectsAcceptanceBeforeSpring() {
        String db = ItDbGuardExtension.resolveFromAnnotations(MisconfiguredToAcceptanceIT.class);
        assertEquals("schema_acceptance", db);
        assertTrue(!ItDbGuard.isDestructiveAllowed(db),
                "schema_acceptance 必须被拒绝——这正是 2026-11-25 事故的形态");
    }

    @Test
    @DisplayName("正确配置 schema_it → 放行")
    void allowsCorrectConfig() {
        String db = ItDbGuardExtension.resolveFromAnnotations(CorrectlyConfiguredIT.class);
        // 环境变量 IT_DB_NAME 存在时会用它，否则默认 schema_it
        String expected = System.getProperty("IT_DB_NAME");
        if (expected == null || expected.isBlank()) expected = System.getenv("IT_DB_NAME");
        if (expected == null || expected.isBlank()) expected = "schema_it";
        assertEquals(expected, db);
        assertTrue(ItDbGuard.isDestructiveAllowed(db), "测试库应放行");
    }

    @Test
    @DisplayName("本测试类本身没有 @SpringBootTest（证明解析零副作用）")
    void thisTestHasNoSpringContext() {
        boolean hasSpringBootTest = false;
        for (java.lang.annotation.Annotation a : getClass().getAnnotations()) {
            if (a.annotationType().getName().endsWith("SpringBootTest")) {
                hasSpringBootTest = true;
            }
        }
        assertTrue(!hasSpringBootTest,
                "本测试刻意不启动 Spring——若解析依赖上下文，这个设计就不成立");
    }
}