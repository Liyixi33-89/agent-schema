package com.schema.bootstrap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 JdbcTemplate 是否被包装（2026-12-01，缺口 3）。
 *
 * ## 为什么必须验证「真的被包装」
 *
 * 光写 BeanPostProcessor 不够——如果它没生效，130 处清理仍然绕过闸门，
 * 等于没修。本测试直接检查注入的 JdbcTemplate 是否为 CGLIB 子类，
 * 并实测「全表清空被拒绝」。
 */
@SpringBootTest(classes = com.schema.bootstrap.SchemaApplication.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://${IT_DB_HOST:localhost}:${IT_DB_PORT:5432}/${IT_DB_NAME:schema_dev}",
        "spring.datasource.username=${IT_DB_USER:schema_dev}",
        "spring.datasource.password=${IT_DB_PASS:schema_local_only}"
})
@ExtendWith(ItDbGuardCondition.class)
class GuardedJdbcTemplateIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @DisplayName("🔴 JdbcTemplate 被包装成 CGLIB 子类（130 处清理才会过闸）")
    void jdbcTemplateIsProxied() {
        // ⚠️ 必须判断「是否为 JdbcTemplate 的子类」，不能用 Proxy.isProxyClass：
        //    那个方法只对 java.lang.reflect.Proxy 生成的接口代理有效，
        //    对 CGLIB 生成的类子类永远返回 false（2026-12-01 实测踩坑）。
        Class<?> actual = jdbc.getClass();
        boolean isCglibSubclass = actual != JdbcTemplate.class
                && JdbcTemplate.class.isAssignableFrom(actual);

        assertTrue(isCglibSubclass,
                "JdbcTemplate 必须是 CGLIB 子类，否则 130 处 IT 清理全部绕过 assertScopedStatement。"
                        + " 实际类型: " + actual.getName());
    }

    @Test
    @DisplayName("🔴 无 WHERE 的全表清空被拒绝（真实拦截生效）")
    void fullTableWipeRejected() {
        try {
            jdbc.update("DELETE FROM ops_notice");
            throw new AssertionError("全表清空应被拒绝，但执行成功了——闸门未生效");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("无 WHERE 的全表清空"),
                    "应为本闸的拒绝消息，实际: " + e.getMessage());
        }
    }

    @Test
    @DisplayName("带 WHERE 的清理正常放行（不误伤）")
    void scopedDeleteAllowed() {
        int n = jdbc.update("DELETE FROM ops_notice WHERE title LIKE 'it-guard-probe-%'");
        assertTrue(n >= 0, "带条件的清理应正常执行");
    }

    @Test
    @DisplayName("只读查询不受影响")
    void readUnaffected() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM ops_notice", Long.class);
        assertTrue(n != null && n >= 0, "查询不应被拦截");
    }
}