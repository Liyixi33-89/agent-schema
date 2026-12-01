package com.schema.bootstrap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 密码泄露源修复验证（2026-11-30，P0）。
 *
 * ## 被修复的真实事故
 *
 * 生产日志出现 12 次密码明文：
 * <pre>
 * Detail: Failing row contains (2, 1, null, Accept!2026, $2a$10$veb0QHqX..., ...)
 *                                       ^account=null  ^name=密码明文
 * </pre>
 *
 * 成因：{@code POST /api/org/members} 只读 {@code body.get("username")}，
 * 调用方传 {@code account} → account=null；同时把密码误填进 {@code name}。
 * DB 的 NOT NULL 约束报错，PostgreSQL 把整行参数写进 {@code Detail:}，
 * Spring 默认处理器再写进 journald（保留 2 周，systemd-journal/adm 组可读）。
 *
 * ## 本测试证明三件事
 *
 * 1. 缺 {@code username} → 400，**不新增 sys_user 行**（因此不可能产生 Failing row）
 * 2. {@code name} 与 {@code initialPassword} 相同 → 400，同样不进 DB
 * 3. 兜底处理器的响应体不含明文 / SQL / 行明细
 *
 * 第 1、2 条用「建号前后行数不变」证明「没进 DB」，比只看状态码更有力。
 */
@SpringBootTest(classes = com.schema.bootstrap.SchemaApplication.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://${IT_DB_HOST:localhost}:${IT_DB_PORT:5432}/${IT_DB_NAME:schema_dev}",
        "spring.datasource.username=${IT_DB_USER:schema_dev}",
        "spring.datasource.password=${IT_DB_PASS:schema_local_only}"
})
@ExtendWith(ItDbGuardCondition.class)
class PasswordLeakPreventionIT {

    @Autowired
    private WebApplicationContext ctx;

    @Autowired
    private JdbcTemplate jdbc;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(ctx).build();
    }

    @Test
    @DisplayName("🔴 传 account 而非 username → 400，且不新增行")
    void missingUsernameRejectedBeforeDb() throws Exception {
        long before = userCount();

        mvc.perform(post("/api/org/members")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"account\":\"wrongfield\",\"name\":\"x\","
                                + "\"initialPassword\":\"ValidPass!2026\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        assertEquals(before, userCount(),
                "校验失败时绝不能新增 sys_user 行——否则会触发 Failing row 泄露");
    }

    @Test
    @DisplayName("🔴 name 与 initialPassword 相同 → 400，且不新增行")
    void nameEqualsPasswordRejectedBeforeDb() throws Exception {
        long before = userCount();
        String secret = "LeakProbe!2026";

        mvc.perform(post("/api/org/members")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"leakprobe_" + System.nanoTime() + "\","
                                + "\"name\":\"" + secret + "\","
                                + "\"initialPassword\":\"" + secret + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        assertEquals(before, userCount(), "字段错位必须被前置拦截");
    }

    @Test
    @DisplayName("兜底处理器：约束冲突响应不含明文 / SQL / 行明细")
    void dataIntegrityHandlerHidesDetails() {
        String secret = "PlainSecret!2026";

        // 造一次真实的 NOT NULL 冲突
        RuntimeException raw = assertThrows(RuntimeException.class, () ->
                jdbc.update("INSERT INTO sys_user (tenant_id, account, name, password_hash, status, "
                                + "must_change_password, failed_attempts, created_at, pwd_version) "
                                + "VALUES (?, ?, ?, ?, 'ACTIVE', true, 0, now(), 1)",
                        1L, null, secret, "$2a$10$dummy"));

        // 观察：原始驱动异常确实携带明文（这正是泄露源）
        System.out.println("[观察] 原始驱动异常含明文? "
                + (String.valueOf(raw.getMessage()).contains(secret) ? "是" : "否"));

        var wrapped = new DataIntegrityViolationException("wrapped", raw);
        Map<String, Object> body = new DataAccessExceptionHandler().dataIntegrity(wrapped).getBody();
        String s = String.valueOf(body);

        assertFalse(s.contains(secret), "响应体不得含明文密码");
        assertFalse(s.contains("Failing row"), "响应体不得含 DB 行明细");
        assertFalse(s.contains("INSERT INTO"), "响应体不得含 SQL 语句");
        assertEquals("DATA_INTEGRITY_VIOLATION", body.get("code"));
    }

    /** 只统计数量，不读取任何敏感列。 */
    private long userCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM sys_user", Long.class);
        return n == null ? -1 : n;
    }
}