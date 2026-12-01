package com.schema.bootstrap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.OffsetDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 会话期限端到端验证（2026-12-01）。
 *
 * ## 与 SessionLimitGuardTest 的分工
 *
 * 单元测试验证「判定逻辑对不对」；本 IT 验证「接线对不对」——
 * 确认 `AuthService.refresh()` 真的调了闸、错误码真的映射到 401。
 *
 * 这是两层不同的风险：逻辑对但没接线 = 完全无效。
 */
@ExtendWith(ItDbGuardCondition.class)
@SpringBootTest(classes = com.schema.bootstrap.SchemaApplication.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://${IT_DB_HOST:localhost}:${IT_DB_PORT:5432}/${IT_DB_NAME:schema_dev}",
        "spring.datasource.username=${IT_DB_USER:schema_dev}",
        "spring.datasource.password=${IT_DB_PASS:schema_local_only}",
        // 缩短期限便于测试（生产默认 12h / 30min）
        "schema.auth.session.absolute-ttl-hours=1",
        "schema.auth.session.idle-ttl-minutes=1",
        // 只豁免一个不存在于测试里的账号，确保测试账号受约束
        "schema.auth.session.exempt-accounts=nonexistent_exempt"
})
class SessionLimitIT {

    @Autowired
    private WebApplicationContext ctx;

    @Autowired
    private JdbcTemplate jdbc;

    private MockMvc mvc;

    @Test
    @DisplayName("🔴 迁移新增 last_used_at 列存在")
    void lastUsedAtColumnExists() {
        Long n = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns "
                        + "WHERE table_name='sys_refresh_token' AND column_name='last_used_at'",
                Long.class);
        assertNotNull(n);
        assertEquals(1L, n, "V22 迁移应已添加 last_used_at 列");
    }

    @Test
    @DisplayName("🔴 闲置超期的 token 刷新 → 401 SESSION_IDLE_EXPIRED")
    void idleExpiredReturns401() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(ctx).build();

        // 造一个闲置超期的 token：last_used_at 在 5 分钟前（配置 1min）
        String token = "idle-probe-" + System.nanoTime();
        String hash = com.schema.iam.infrastructure.security.JwtCodec.hashRefreshToken(token);

        long userId = ensureUser();
        jdbc.update("INSERT INTO sys_refresh_token "
                        + "(tenant_id, user_id, token_hash, revoked, expires_at, created_at, last_used_at, csrf_value) "
                        + "VALUES (1, ?, ?, false, now() + interval '7 days', "
                        + "        now() - interval '10 minutes', now() - interval '5 minutes', 'x')",
                userId, hash);

        try {
            var resp = mvc.perform(
                            org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                    .post("/api/auth/refresh")
                                    .cookie(new jakarta.servlet.http.Cookie("schema_rt", token))
                                    .header("Origin", "http://localhost"))
                    .andReturn().getResponse();

            assertEquals(401, resp.getStatus(), "闲置超期应返回 401");
            String body = resp.getContentAsString();
            org.junit.jupiter.api.Assertions.assertTrue(
                    body.contains("SESSION_IDLE_EXPIRED"),
                    "应返回 SESSION_IDLE_EXPIRED，实际: " + body);
        } finally {
            jdbc.update("DELETE FROM sys_refresh_token WHERE token_hash = ?", hash);
        }
    }

    @Test
    @DisplayName("🔴 绝对超期的 token 刷新 → 401 SESSION_ABSOLUTE_EXPIRED")
    void absoluteExpiredReturns401() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(ctx).build();

        String token = "abs-probe-" + System.nanoTime();
        String hash = com.schema.iam.infrastructure.security.JwtCodec.hashRefreshToken(token);

        long userId = ensureUser();
        // created_at 在 2 小时前（配置 1h），但 last_used_at 刚刚
        jdbc.update("INSERT INTO sys_refresh_token "
                        + "(tenant_id, user_id, token_hash, revoked, expires_at, created_at, last_used_at, csrf_value) "
                        + "VALUES (1, ?, ?, false, now() + interval '7 days', "
                        + "        now() - interval '2 hours', now(), 'x')",
                userId, hash);

        try {
            var resp = mvc.perform(
                            org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                    .post("/api/auth/refresh")
                                    .cookie(new jakarta.servlet.http.Cookie("schema_rt", token))
                                    .header("Origin", "http://localhost"))
                    .andReturn().getResponse();

            assertEquals(401, resp.getStatus());
            org.junit.jupiter.api.Assertions.assertTrue(
                    resp.getContentAsString().contains("SESSION_ABSOLUTE_EXPIRED"),
                    "应返回 SESSION_ABSOLUTE_EXPIRED，实际: " + resp.getContentAsString());
        } finally {
            jdbc.update("DELETE FROM sys_refresh_token WHERE token_hash = ?", hash);
        }
    }

    @Test
    @DisplayName("存量 token（last_used_at 为 null）不被立刻踢下线")
    void legacyTokenWithoutLastUsedStillWorks() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(ctx).build();

        String token = "legacy-probe-" + System.nanoTime();
        String hash = com.schema.iam.infrastructure.security.JwtCodec.hashRefreshToken(token);

        long userId = ensureUser();
        // last_used_at = NULL（迁移前的存量行），created_at 在 30 分钟内
        jdbc.update("INSERT INTO sys_refresh_token "
                        + "(tenant_id, user_id, token_hash, revoked, expires_at, created_at, last_used_at, csrf_value) "
                        + "VALUES (1, ?, ?, false, now() + interval '7 days', "
                        + "        now() - interval '20 minutes', NULL, 'x')",
                userId, hash);

        try {
            var resp = mvc.perform(
                            org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                    .post("/api/auth/refresh")
                                    .cookie(new jakarta.servlet.http.Cookie("schema_rt", token))
                                    .header("Origin", "http://localhost"))
                    .andReturn().getResponse();

            String body = resp.getContentAsString();
            // 不应因 last_used_at=null 被判闲置超期
            org.junit.jupiter.api.Assertions.assertFalse(
                    body.contains("SESSION_IDLE_EXPIRED"),
                    "存量 null 不应判闲置超期，实际: " + body);
        } finally {
            jdbc.update("DELETE FROM sys_refresh_token WHERE token_hash = ?", hash);
        }
    }

    /** 确保有一个可用的测试用户，返回其 id。 */
    private long ensureUser() {
        var rows = jdbc.queryForList(
                "SELECT id FROM sys_user WHERE account = 'session_limit_probe'");
        if (!rows.isEmpty()) {
            return ((Number) rows.get(0).get("id")).longValue();
        }
        jdbc.update("INSERT INTO sys_user (tenant_id, account, name, password_hash, status) "
                + "VALUES (1, 'session_limit_probe', 'Probe', 'x', 'ACTIVE')");
        Long id = jdbc.queryForObject(
                "SELECT id FROM sys_user WHERE account = 'session_limit_probe'", Long.class);
        return id == null ? -1 : id;
    }
}