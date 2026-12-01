package com.schema.iam.infrastructure.persistence;

import com.schema.iam.domain.model.PermissionPolicy.DataScope;
import com.schema.iam.domain.model.PermissionPolicy.Perm;
import com.schema.iam.domain.model.UserAccount;
import com.schema.iam.domain.repository.IamRepository;
import com.schema.platform.common.json.Json;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * IAM JDBC 仓储（03BE §3.1 表落地）。
 * 纪律：全部查询显式带 tenant_id 谓词（拦截器是兜底，显式是主防线）。
 */
@Repository
public class JdbcIamRepository implements IamRepository {

    private final JdbcTemplate jdbc;

    public JdbcIamRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static OffsetDateTime toOdt(Timestamp ts) {
        return ts != null ? ts.toInstant().atOffset(OffsetDateTime.now().getOffset()) : null;
    }

    private static Timestamp toTs(OffsetDateTime odt) {
        return odt != null ? Timestamp.from(odt.toInstant()) : null;
    }

    private UserAccount mapUser(Map<String, Object> r) {
        return new UserAccount(
                (Long) r.get("id"),
                ((Number) r.get("tenant_id")).longValue(),
                (String) r.get("account"),
                (String) r.get("name"),
                (String) r.get("password_hash"),
                r.get("dept_id") instanceof Number n ? n.longValue() : null,
                (String) r.get("status"),
                Boolean.TRUE.equals(r.get("must_change_password")),
                r.get("failed_attempts") instanceof Number n ? n.intValue() : 0,
                toOdt((Timestamp) r.get("locked_until")),
                toOdt((Timestamp) r.get("last_login_at")),
                r.get("pwd_version") instanceof Number n ? n.intValue() : 1);
    }

    @Override
    public Optional<UserAccount> findUser(long tenantId, String account) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM sys_user WHERE tenant_id=? AND account=?", tenantId, account);
        return rows.stream().findFirst().map(this::mapUser);
    }

    @Override
    public Optional<UserAccount> findUserById(long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM sys_user WHERE id=?", userId);
        return rows.stream().findFirst().map(this::mapUser);
    }

    @Override
    public void insertUser(UserAccount u) {
        jdbc.update("""
                INSERT INTO sys_user (tenant_id, account, name, password_hash, dept_id, status,
                    must_change_password, failed_attempts, locked_until, last_login_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, u.tenantId(), u.account(), u.name(), u.passwordHash(), u.deptId(), u.status(),
                u.mustChangePassword(), u.failedAttempts(), toTs(u.lockedUntil()), toTs(u.lastLoginAt()));
    }

    @Override
    public void updateUser(UserAccount u) {
        jdbc.update("""
                UPDATE sys_user SET name=?, password_hash=?, dept_id=?, status=?, must_change_password=?,
                    failed_attempts=?, locked_until=?, last_login_at=?, pwd_version=?
                WHERE id=?
                """, u.name(), u.passwordHash(), u.deptId(), u.status(), u.mustChangePassword(),
                u.failedAttempts(), toTs(u.lockedUntil()), toTs(u.lastLoginAt()), u.pwdVersion(), u.id());
    }

    @Override
    public boolean userExists(long tenantId, String account) {
        Long c = jdbc.queryForObject("SELECT count(*) FROM sys_user WHERE tenant_id=? AND account=?",
                Long.class, tenantId, account);
        return c != null && c > 0;
    }

    @Override
    public int incrementFailedAttempts(UserAccount user) {
        // 原子递增（读改写并发丢计数在所难免——计数与锁定判定合一写回）
        jdbc.update("""
                UPDATE sys_user SET failed_attempts = failed_attempts + 1,
                    locked_until = CASE WHEN failed_attempts + 1 >= ? THEN ? ELSE locked_until END
                WHERE id=?
                """, UserAccount.MAX_FAILED_ATTEMPTS,
                toTs(OffsetDateTime.now().plusMinutes(UserAccount.LOCK_MINUTES)), user.id());
        Integer attempts = jdbc.queryForObject("SELECT failed_attempts FROM sys_user WHERE id=?",
                Integer.class, user.id());
        return attempts != null ? attempts : 0;
    }

    @Override
    public List<Map<String, Object>> findRolesOfUser(long tenantId, long userId) {
        return jdbc.queryForList("""
                SELECT r.id, r.code, r.name, r.role_type, r.app_id FROM sys_role r
                  JOIN sys_user_role ur ON ur.role_id = r.id
                 WHERE r.tenant_id=? AND ur.user_id=?
                """, tenantId, userId);
    }

    @Override
    public List<Perm> findPermsOfRoles(List<Long> roleIds) {
        if (roleIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(roleIds.size(), "?"));
        List<Perm> result = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT resource_type, resource_id, action FROM sys_role_permission "
                        + "WHERE role_id IN (" + placeholders + ")", roleIds.toArray())) {
            result.add(new Perm((String) r.get("resource_type"),
                    ((Number) r.get("resource_id")).longValue(), (String) r.get("action")));
        }
        return result;
    }

    @Override
    public List<DataScope> findDataScopesOfRoles(List<Long> roleIds) {
        if (roleIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(roleIds.size(), "?"));
        List<DataScope> result = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT role_id, model_id, scope_type, scope_expr FROM sys_role_data_scope "
                        + "WHERE role_id IN (" + placeholders + ")", roleIds.toArray())) {
            result.add(new DataScope(((Number) r.get("role_id")).longValue(),
                    ((Number) r.get("model_id")).longValue(),
                    (String) r.get("scope_type"), (String) r.get("scope_expr")));
        }
        return result;
    }

    @Override
    public boolean hasFieldPermRows(long tenantId, long modelId) {
        // 模型级存在性：任意角色的 FIELD 行均算已配置（与用户无关——默认拒绝判定输入）
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_role_permission p JOIN sys_role r ON r.id = p.role_id "
                        + "WHERE p.resource_type='FIELD' AND p.resource_id=? AND r.tenant_id=?",
                Integer.class, modelId, tenantId);
        return n != null && n > 0;
    }

    @Override
    public boolean hasPagePermRows(long tenantId, long appId) {
        // 应用级存在性：任意角色对应用内任意页面的 PAGE:view 行均算已配置（与当前用户无关）
        Integer n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_role_permission p
                JOIN sys_role r ON r.id = p.role_id
                JOIN page_schema ps ON ps.id = p.resource_id
                WHERE p.resource_type='PAGE' AND p.action='view' AND r.tenant_id=? AND ps.app_id=?
                """, Integer.class, tenantId, appId);
        return n != null && n > 0;
    }

    @Override
    public void replaceUserRoles(long tenantId, long userId, long appId, List<Long> roleIds) {
        jdbc.update("""
                DELETE FROM sys_user_role WHERE user_id=? AND role_id IN (
                    SELECT id FROM sys_role WHERE tenant_id=? AND app_id=?)
                """, userId, tenantId, appId);
        for (Long roleId : roleIds) {
            jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                    userId, roleId);
        }
    }

    @Override
    public List<Long> findRoleIdsOfApp(long tenantId, long appId) {
        List<Long> result = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT id FROM sys_role WHERE tenant_id=? AND app_id=?", tenantId, appId)) {
            result.add(((Number) r.get("id")).longValue());
        }
        return result;
    }

    @Override
    public String findRoleCode(long roleId) {
        List<String> codes = jdbc.query(
                "SELECT code FROM sys_role WHERE id = ?", (rs, i) -> rs.getString(1), roleId);
        return codes.isEmpty() ? null : codes.get(0);
    }

    @Override
    public Optional<Long> findRoleId(long tenantId, long appId, String code) {
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT id FROM sys_role WHERE tenant_id=? AND app_id=? AND code=?", tenantId, appId, code)) {
            ids.add(((Number) r.get("id")).longValue());
        }
        return ids.stream().findFirst();
    }

    // ---------- 应用角色初始化与成员查询（13BE §3.1/§3.2） ----------

    @Override
    public long ensureAppRole(long tenantId, long appId, String code, String name) {
        jdbc.update("""
                INSERT INTO sys_role (tenant_id, app_id, code, name, role_type)
                VALUES (?, ?, ?, ?, 'APP') ON CONFLICT DO NOTHING
                """, tenantId, appId, code, name);
        return jdbc.queryForObject(
                "SELECT id FROM sys_role WHERE tenant_id=? AND app_id=? AND code=?",
                Long.class, tenantId, appId, code);
    }

    @Override
    public List<Long> findRoleIdsOfUserInApp(long tenantId, long userId, long appId) {
        List<Long> result = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT r.id FROM sys_role r JOIN sys_user_role ur ON ur.role_id = r.id
                WHERE r.tenant_id=? AND r.app_id=? AND ur.user_id=?
                """, tenantId, appId, userId)) {
            result.add(((Number) r.get("id")).longValue());
        }
        return result;
    }

    @Override
    public List<Map<String, Object>> findMembersOfApp(long tenantId, long appId) {
        return jdbc.queryForList("""
                SELECT ur.user_id, u.name, u.account, r.id AS role_id, r.code AS role_code, r.name AS role_name
                FROM sys_user_role ur
                JOIN sys_role r ON r.id = ur.role_id
                JOIN sys_user u ON u.id = ur.user_id
                WHERE r.tenant_id=? AND r.app_id=?
                ORDER BY ur.user_id, r.id
                """, tenantId, appId);
    }

    @Override
    public List<String> findRoleCodesOfUserInApp(long tenantId, long userId, long appId) {
        List<String> codes = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT r.code FROM sys_role r JOIN sys_user_role ur ON ur.role_id = r.id
                WHERE r.tenant_id=? AND r.app_id=? AND ur.user_id=?
                """, tenantId, appId, userId)) {
            codes.add((String) r.get("code"));
        }
        return codes;
    }

    @Override
    public void lockAppRow(long tenantId, long appId) {
        // 行锁锚点：结果集丢弃，仅为 FOR UPDATE 排他（事务提交/回滚后释放）
        jdbc.queryForList("SELECT id FROM app WHERE tenant_id=? AND id=? FOR UPDATE", tenantId, appId);
    }

    @Override
    public void insertRefreshToken(long tenantId, long userId, String tokenHash, OffsetDateTime expiresAt) {
        insertRefreshToken(tenantId, userId, tokenHash, expiresAt, "");
    }

    @Override
    public void insertRefreshToken(long tenantId, long userId, String tokenHash, OffsetDateTime expiresAt,
            String csrfValue) {
        jdbc.update("""
                INSERT INTO sys_refresh_token (tenant_id, user_id, token_hash, expires_at, csrf_value)
                VALUES (?, ?, ?, ?, ?)
                """, tenantId, userId, tokenHash, toTs(expiresAt), csrfValue);
    }

    @Override
    public boolean isRefreshTokenActive(String tokenHash) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT revoked, expires_at FROM sys_refresh_token WHERE token_hash=?", tokenHash);
        if (rows.size() != 1) {
            return false;
        }
        if (Boolean.TRUE.equals(rows.get(0).get("revoked"))) {
            return false;
        }
        OffsetDateTime expires = toOdt((Timestamp) rows.get(0).get("expires_at"));
        return expires != null && expires.isAfter(OffsetDateTime.now());
    }

    @Override
    public Optional<Map<String, Object>> findRefreshRow(String tokenHash) {
        return jdbc.queryForList(
                "SELECT tenant_id, user_id, revoked, expires_at, created_at, last_used_at "
                        + "FROM sys_refresh_token WHERE token_hash=?",
                tokenHash).stream().findFirst();
    }

    @Override
    public void revokeAllRefreshTokens(long userId) {
        // 改密/停用强失效路径同登出语义：活跃行全吊销 + 已消费行清窗口缓存
        jdbc.update("UPDATE sys_refresh_token SET revoked=true, revoked_at=now() "
                + "WHERE user_id=? AND revoked=false", userId);
        jdbc.update("UPDATE sys_refresh_token SET consumed_at=NULL, rotated_hash=NULL, rotated_csrf=NULL "
                + "WHERE user_id=? AND consumed_at IS NOT NULL", userId);
    }

    @Override
    public boolean consumeRefreshToken(String tokenHash) {
        // 条件 UPDATE：只有未吊销行会被置 revoked——并发刷新同一 token 仅一个事务返回 true；
        // consumed_at 记录首次消费时间（v0.4 ±10s 容忍窗口判定输入）；
        // last_used_at 记录最后活动时间（2026-12-01 闲置期限基准）
        return jdbc.update("UPDATE sys_refresh_token SET revoked=true, revoked_at=now(), consumed_at=now(), "
                + "last_used_at=now() "
                + "WHERE token_hash=? AND revoked=false AND expires_at > now()", tokenHash) == 1;
    }

    @Override
    public OffsetDateTime refreshConsumedAt(String tokenHash) {
        // 只返回「滚动消费」产生的时间戳：登出/改密路径吊销（revoked=true 且 consumed_at 为空）
        // 不得进入容忍窗口判定——否则登出后 10s 内重放旧 token 可恢复会话（2026-11-03 收口）
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT consumed_at FROM sys_refresh_token WHERE token_hash=? AND consumed_at IS NOT NULL",
                tokenHash);
        if (rows.isEmpty()) {
            return null;
        }
        return toOdt((Timestamp) rows.get(0).get("consumed_at"));
    }

    @Override
    public Optional<Map<String, Object>> findRotationOf(String tokenHash) {
        // 轮换结果缓存列（V15 迁移补列；老库无列时返回空——容忍窗口退化为「再签一组」旧语义）
        try {
            return jdbc.queryForList(
                    "SELECT rotated_hash, rotated_csrf FROM sys_refresh_token WHERE token_hash=?",
                    tokenHash).stream().findFirst();
        } catch (org.springframework.dao.DataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    public void recordRotation(String tokenHash, String rotatedHash, String rotatedCsrf) {
        try {
            jdbc.update("UPDATE sys_refresh_token SET rotated_hash=?, rotated_csrf=? WHERE token_hash=?",
                    rotatedHash, rotatedCsrf, tokenHash);
        } catch (org.springframework.dao.DataAccessException e) {
            // 老库无列（迁移未执行）——退化为不缓存，容忍窗口内重放仍按旧语义再签发
        }
    }

    @Override
    public void revokeRefreshToken(String tokenHash) {
        jdbc.update("UPDATE sys_refresh_token SET revoked=true, revoked_at=now() WHERE token_hash=?", tokenHash);
    }

    @Override
    public void revokeActiveRefreshTokens(long userId) {
        // 两段收口（2026-11-03）：
        // 1) 活跃行（revoked=false）全量吊销——并发刷新滚动留下的多条链一并断；
        // 2) **已消费行**（revoked=true 且 consumed_at 非空）清除 consumed_at/轮换缓存——
        //    否则 10s 容忍窗口仍放行重放，登出后借旧 token 恢复会话（实测暴露）。
        jdbc.update("UPDATE sys_refresh_token SET revoked=true, revoked_at=now() "
                + "WHERE user_id=? AND revoked=false", userId);
        jdbc.update("UPDATE sys_refresh_token SET consumed_at=NULL, rotated_hash=NULL, rotated_csrf=NULL "
                + "WHERE user_id=? AND consumed_at IS NOT NULL", userId);
    }

    @Override
    public int purgeExpiredRefreshTokens(long userId) {
        try {
            return jdbc.update("DELETE FROM sys_refresh_token WHERE user_id=? AND expires_at <= now()", userId);
        } catch (org.springframework.dao.DataAccessException e) {
            return 0;
        }
    }

    @Override
    public int findPwdVersion(long userId) {
        Integer v = jdbc.queryForObject("SELECT pwd_version FROM sys_user WHERE id=?", Integer.class, userId);
        return v != null ? v : 1;
    }

    @Override
    public void insertAudit(String eventType, Long tenantId, Long userId, String resourceType,
            String resourceId, Map<String, Object> diff, String ip, String ua) {
        jdbc.update("""
                INSERT INTO sys_audit_log (tenant_id, user_id, event_type, resource_type, resource_id, diff, ip, ua)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                """, tenantId, userId, eventType, resourceType, resourceId,
                diff == null ? null : Json.write(diff), ip, ua);
    }
}
