package com.schema.iam.infrastructure.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话 Cookie 环境前缀隔离（2026-11-30 P1）。
 *
 * ## 要证明什么
 *
 * 主站与验收面同 IP 同端口（`/` vs `/accept/`），原先三枚 Cookie 同名，
 * 只有 Path 不同。浏览器发请求到验收 API 时两套同名 Cookie 会同时上报，
 * 而后端 `read()` 只能取第一个——**Servlet 的 Cookie 对象不含 Path**，
 * 无法判断读到的是哪套环境的值。实测后果：
 * - 先登录 `/admin/` 再开 `/accept/designer/` → 登录失败（用户报告）
 * - 验收登出会连带清掉主站的 CSRF
 *
 * 本类验证前缀机制能从根本上消除同名冲突。
 */
class SessionCookiesTest {

    @AfterEach
    void restoreDefault() {
        // 每个用例后恢复主站默认，避免污染其它测试
        SessionCookies.bindPrefix("schema");
    }

    @Test
    @DisplayName("默认前缀为主站 schema")
    void defaultPrefixIsSchema() {
        SessionCookies.bindPrefix("schema");
        assertEquals("schema_at", SessionCookies.at());
        assertEquals("schema_rt", SessionCookies.rt());
        assertEquals("schema_csrf", SessionCookies.csrf());
    }

    @Test
    @DisplayName("🔴 验收前缀产出不同的 Cookie 名（消除同名冲突）")
    void acceptPrefixProducesDistinctNames() {
        SessionCookies.bindPrefix("schema");
        String prodAt = SessionCookies.at();
        String prodRt = SessionCookies.rt();
        String prodCsrf = SessionCookies.csrf();

        SessionCookies.bindPrefix("schema_accept");
        String accAt = SessionCookies.at();
        String accRt = SessionCookies.rt();
        String accCsrf = SessionCookies.csrf();

        // 三枚两两都必须不同——否则浏览器仍会同时上报同名 Cookie
        assertNotEquals(prodAt, accAt, "access cookie 名必须不同");
        assertNotEquals(prodRt, accRt, "refresh cookie 名必须不同");
        assertNotEquals(prodCsrf, accCsrf, "csrf cookie 名必须不同");

        assertEquals("schema_accept_at", accAt);
        assertEquals("schema_accept_rt", accRt);
        assertEquals("schema_accept_csrf", accCsrf);
    }

    @Test
    @DisplayName("非法前缀直接拒绝（配置错了宁可起不来）")
    void rejectsUnknownPrefix() {
        assertThrows(IllegalArgumentException.class, () -> SessionCookies.bindPrefix("prod"));
        assertThrows(IllegalArgumentException.class, () -> SessionCookies.bindPrefix(""));
        assertThrows(IllegalArgumentException.class, () -> SessionCookies.bindPrefix(null));
        assertThrows(IllegalArgumentException.class, () -> SessionCookies.bindPrefix("schema_prod"));
    }

    @Test
    @DisplayName("前缀白名单只有受控的两个值")
    void onlyTwoAllowedValues() {
        SessionCookies.bindPrefix("schema");
        assertEquals("schema", SessionCookies.currentPrefix());
        SessionCookies.bindPrefix("schema_accept");
        assertEquals("schema_accept", SessionCookies.currentPrefix());
    }

    @Test
    @DisplayName("兼容常量仍为主站默认名（既有测试依赖）")
    void legacyConstantsUnchanged() {
        assertEquals("schema_at", SessionCookies.AT);
        assertEquals("schema_rt", SessionCookies.RT);
        assertEquals("schema_csrf", SessionCookies.CSRF);
        // 常量不随 prefix 变化——它们代表主站默认名的语义
        SessionCookies.bindPrefix("schema_accept");
        assertEquals("schema_at", SessionCookies.AT,
                "常量语义是'主站默认名'，不应随运行时前缀变化");
    }

    @Test
    @DisplayName("bindPrefix 幂等（重复绑定同一值不出错）")
    void bindIsIdempotent() {
        SessionCookies.bindPrefix("schema_accept");
        SessionCookies.bindPrefix("schema_accept");
        assertEquals("schema_accept", SessionCookies.currentPrefix());
        assertTrue(SessionCookies.at().startsWith("schema_accept_"));
    }
}