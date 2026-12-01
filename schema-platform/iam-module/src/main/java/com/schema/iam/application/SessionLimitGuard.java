package com.schema.iam.application;

import com.schema.platform.common.web.BizException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;

/**
 * 会话期限闸（2026-12-01）。
 *
 * ## 背景：当前只有滑动窗口，没有硬上限
 *
 * 改造前 refresh token 是**滑动 7 天**——每次刷新重置 7 天。
 * 用户只要每 7 天活跃一次，就能**永久保持登录**，没有任何上限。
 *
 * 本类补两项此前完全缺失的能力：
 *
 * | 期限 | 起算点 | 作用 |
 * |---|---|---|
 * | **绝对**（12h） | 首次登录（`created_at`） | 长期不重新认证 |
 * | **闲置**（30min） | 最后活动（`last_used_at`） | 人走未退出 |
 *
 * 两者独立：即使一直操作，到 12h 也必须重新登录；
 * 即使远未到 12h，闲置 30min 也要重新登录。
 *
 * ## 为什么不复用 expires_at
 *
 * `expires_at` 是**滑动期限**（每刷新重置），语义是「这行什么时候该删」。
 * 而绝对/闲置期限是业务规则，必须在应用层独立计算——
 * 否则改滑动窗口就会连带改变安全策略。
 *
 * ## 实际生效期限
 *
 * ```
 * min(last_used_at + idle_ttl,
 *     created_at   + absolute_ttl,
 *     expires_at)
 * ```
 *
 * ## 管理员豁免
 *
 * 运维排障需要长时间会话。豁免按用户名精确匹配（不按角色——
 * 角色可能在运行时被改，用户名更稳定）。
 *
 * ⚠️ 豁免是**配置项**而非硬编码：`schema.auth.session.exempt-accounts`。
 * 默认只含 `admin` / `accept_admin`。
 */
@Component
public class SessionLimitGuard {

    /** 绝对期限：从首次登录起算，默认 12 小时。 */
    private final Duration absoluteTtl;

    /** 闲置期限：从最后活动起算，默认 30 分钟。 */
    private final Duration idleTtl;

    /** 豁免账号（精确匹配用户名，区分大小写）。 */
    private final java.util.Set<String> exemptAccounts;

    public SessionLimitGuard(
            @Value("${schema.auth.session.absolute-ttl-hours:12}") long absoluteTtlHours,
            @Value("${schema.auth.session.idle-ttl-minutes:30}") long idleTtlMinutes,
            @Value("${schema.auth.session.exempt-accounts:admin,accept_admin}") String exemptRaw) {
        this.absoluteTtl = Duration.ofHours(absoluteTtlHours);
        this.idleTtl = Duration.ofMinutes(idleTtlMinutes);
        this.exemptAccounts = parseExempt(exemptRaw);
    }

    private static java.util.Set<String> parseExempt(String raw) {
        if (raw == null || raw.isBlank()) {
            return java.util.Set.of();
        }
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String s : raw.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return java.util.Collections.unmodifiableSet(out);
    }

    /** 供测试/自检查看生效配置。 */
    public Duration absoluteTtl() {
        return absoluteTtl;
    }

    public Duration idleTtl() {
        return idleTtl;
    }

    public boolean isExempt(String account) {
        return account != null && exemptAccounts.contains(account);
    }

    /**
     * 刷新**之前**校验会话期限。
     *
     * @param account 账号名（用于豁免判定）
     * @param row     `sys_refresh_token` 行（需含 created_at / last_used_at）
     * @param now     当前时间（显式传入便于测试）
     * @throws BizException 绝对或闲置期限已到
     */
    public void assertWithinLimits(String account, Map<String, Object> row, OffsetDateTime now) {
        if (isExempt(account)) {
            return;   // 运维账号不限
        }

        OffsetDateTime createdAt = toOdt(row.get("created_at"));
        OffsetDateTime lastUsedAt = toOdt(row.get("last_used_at"));

        // 绝对期限：created_at 缺失时无法判定，跳过（不误杀）
        if (createdAt != null && now.isAfter(createdAt.plus(absoluteTtl))) {
            throw new BizException("SESSION_ABSOLUTE_EXPIRED",
                    "会话已达最长时限，请重新登录");
        }

        // 闲置期限：last_used_at 为 null 表示「迁移前的存量行」
        // → 视为刚刚用过（用户要求 ④-b：不让迁移把在线用户踢下线）
        //   绝对期限仍按 created_at 生效，所以不会被无限延长
        if (lastUsedAt != null && now.isAfter(lastUsedAt.plus(idleTtl))) {
            throw new BizException("SESSION_IDLE_EXPIRED",
                    "长时间未操作，请重新登录");
        }
    }

    /** java.sql.Timestamp / OffsetDateTime → OffsetDateTime（容错）。 */
    private static OffsetDateTime toOdt(Object v) {
        if (v == null) return null;
        if (v instanceof OffsetDateTime odt) return odt;
        if (v instanceof java.sql.Timestamp ts) return ts.toInstant().atOffset(java.time.ZoneOffset.UTC);
        if (v instanceof java.time.Instant i) return i.atOffset(java.time.ZoneOffset.UTC);
        return null;
    }
}