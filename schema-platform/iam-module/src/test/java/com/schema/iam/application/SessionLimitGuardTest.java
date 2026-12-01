package com.schema.iam.application;

import com.schema.platform.common.web.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 会话期限闸（2026-12-01）。
 *
 * ## 背景
 *
 * 改造前 refresh 是**滑动 7 天**——每刷新重置 7 天，
 * 用户每 7 天活跃一次就能**永久登录**，没有硬上限。
 *
 * 补两项此前缺失的能力：
 * - **绝对 12h**：从首次登录（created_at）起算
 * - **闲置 30min**：从最后活动（last_used_at）起算
 */
class SessionLimitGuardTest {

    private static final OffsetDateTime NOW =
            OffsetDateTime.of(2026, 12, 1, 12, 0, 0, 0, java.time.ZoneOffset.UTC);

    private static SessionLimitGuard guard(long absHours, long idleMinutes, String exempt) {
        return new SessionLimitGuard(absHours, idleMinutes, exempt);
    }

    private static Map<String, Object> row(OffsetDateTime createdAt, OffsetDateTime lastUsedAt) {
        Map<String, Object> m = new HashMap<>();
        m.put("created_at", createdAt);
        m.put("last_used_at", lastUsedAt);
        return m;
    }

    // ---------- 绝对期限 ----------

    @Test
    @DisplayName("绝对期限：11h59m 前登录 → 放行（未到 12h）")
    void absoluteWithinLimit() {
        SessionLimitGuard g = guard(12, 30, "");
        Map<String, Object> r = row(NOW.minusHours(11).minusMinutes(59), NOW.minusMinutes(1));
        assertDoesNotThrow(() -> g.assertWithinLimits("u", r, NOW));
    }

    @Test
    @DisplayName("🔴 绝对期限：12h01m 前登录 → 即使刚刚活跃也被拒")
    void absoluteExpiredEvenIfActive() {
        SessionLimitGuard g = guard(12, 30, "");
        // last_used_at 是 1 分钟前（活跃），但 created_at 超过 12h
        Map<String, Object> r = row(NOW.minusHours(12).minusMinutes(1), NOW.minusMinutes(1));

        BizException e = assertThrows(BizException.class,
                () -> g.assertWithinLimits("u", r, NOW));
        assertEquals("SESSION_ABSOLUTE_EXPIRED", e.code(),
                "绝对期限到点必须重新登录，不能因持续活跃而延长");
    }

    @Test
    @DisplayName("绝对期限：恰好 12h 整 → 放行（边界不含等于）")
    void absoluteExactlyAtLimit() {
        SessionLimitGuard g = guard(12, 30, "");
        Map<String, Object> r = row(NOW.minusHours(12), NOW.minusMinutes(1));
        assertDoesNotThrow(() -> g.assertWithinLimits("u", r, NOW),
                "isAfter 判定：恰好等于不算超期");
    }

    // ---------- 闲置期限 ----------

    @Test
    @DisplayName("闲置：29 分钟未操作 → 放行")
    void idleWithinLimit() {
        SessionLimitGuard g = guard(12, 30, "");
        Map<String, Object> r = row(NOW.minusHours(1), NOW.minusMinutes(29));
        assertDoesNotThrow(() -> g.assertWithinLimits("u", r, NOW));
    }

    @Test
    @DisplayName("🔴 闲置：31 分钟未操作 → 拒绝")
    void idleExpired() {
        SessionLimitGuard g = guard(12, 30, "");
        Map<String, Object> r = row(NOW.minusHours(1), NOW.minusMinutes(31));

        BizException e = assertThrows(BizException.class,
                () -> g.assertWithinLimits("u", r, NOW));
        assertEquals("SESSION_IDLE_EXPIRED", e.code());
    }

    @Test
    @DisplayName("🔴 闲置：last_used_at 为 null（迁移前存量行）→ 视为刚用过，放行")
    void idleNullTreatedAsJustUsed() {
        SessionLimitGuard g = guard(12, 30, "");
        Map<String, Object> r = row(NOW.minusHours(1), null);
        assertDoesNotThrow(() -> g.assertWithinLimits("u", r, NOW),
                "存量 token 不应因迁移被全部踢下线（用户要求 ④-b）");
    }

    @Test
    @DisplayName("🔴 闲置为 null 但绝对期限已到 → 仍拒绝（不能被 null 无限延长）")
    void idleNullStillSubjectToAbsolute() {
        SessionLimitGuard g = guard(12, 30, "");
        Map<String, Object> r = row(NOW.minusHours(13), null);
        BizException e = assertThrows(BizException.class,
                () -> g.assertWithinLimits("u", r, NOW));
        assertEquals("SESSION_ABSOLUTE_EXPIRED", e.code());
    }

    // ---------- 管理员豁免 ----------

    @Test
    @DisplayName("🔴 豁免账号不受任何期限约束")
    void exemptAccountsSkipLimits() {
        SessionLimitGuard g = guard(12, 30, "admin,accept_admin");
        // 绝对和闲置都严重超期
        Map<String, Object> r = row(NOW.minusDays(3), NOW.minusDays(2));
        assertDoesNotThrow(() -> g.assertWithinLimits("admin", r, NOW));
        assertDoesNotThrow(() -> g.assertWithinLimits("accept_admin", r, NOW));
    }

    @Test
    @DisplayName("非豁免账号仍受限")
    void nonExemptStillLimited() {
        SessionLimitGuard g = guard(12, 30, "admin,accept_admin");
        Map<String, Object> r = row(NOW.minusDays(3), NOW.minusDays(2));
        assertThrows(BizException.class,
                () -> g.assertWithinLimits("normal_user", r, NOW));
    }

    @Test
    @DisplayName("豁免清单解析：空格与空项容错")
    void exemptParsing() {
        SessionLimitGuard g = guard(12, 30, " admin , , accept_admin , ");
        assertEquals(true, g.isExempt("admin"));
        assertEquals(true, g.isExempt("accept_admin"));
        assertEquals(false, g.isExempt(""));
        assertEquals(false, g.isExempt(null));
        assertEquals(false, g.isExempt("Admin"));   // 区分大小写
    }

    @Test
    @DisplayName("空豁免配置 → 谁都不豁免")
    void emptyExemptMeansNone() {
        SessionLimitGuard g = guard(12, 30, "");
        assertEquals(false, g.isExempt("admin"));
    }

    // ---------- 配置边界 ----------

    @Test
    @DisplayName("created_at 为 null → 无法判定绝对期限，跳过（不误杀）")
    void nullCreatedAtSkipsAbsolute() {
        SessionLimitGuard g = guard(12, 30, "");
        Map<String, Object> r = row(null, NOW.minusMinutes(1));
        assertDoesNotThrow(() -> g.assertWithinLimits("u", r, NOW));
    }

    @Test
    @DisplayName("TTL 配置生效（读的是构造参数）")
    void ttlConfigApplied() {
        SessionLimitGuard g = guard(1, 5, "");
        assertEquals(Duration.ofHours(1), g.absoluteTtl());
        assertEquals(Duration.ofMinutes(5), g.idleTtl());

        // 1h + 1min 前登录 → 超绝对期限
        Map<String, Object> r = row(NOW.minusHours(1).minusMinutes(1), NOW.minusMinutes(1));
        BizException e = assertThrows(BizException.class,
                () -> g.assertWithinLimits("u", r, NOW));
        assertEquals("SESSION_ABSOLUTE_EXPIRED", e.code());
    }

    @Test
    @DisplayName("Timestamp 类型的时间也能解析（JDBC 返回类型）")
    void handlesTimestampType() {
        SessionLimitGuard g = guard(12, 30, "");
        Map<String, Object> r = new HashMap<>();
        r.put("created_at", java.sql.Timestamp.from(
                NOW.minusHours(1).toInstant()));
        r.put("last_used_at", java.sql.Timestamp.from(
                NOW.minusMinutes(1).toInstant()));
        assertDoesNotThrow(() -> g.assertWithinLimits("u", r, NOW));
    }
}