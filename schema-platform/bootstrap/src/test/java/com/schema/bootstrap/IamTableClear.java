package com.schema.bootstrap;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * IAM 表的「有意全表清空」豁免（2026-12-01）。
 *
 * ## 为什么要豁免
 *
 * {@link ItDbGuard#assertScopedStatement(String)} 会拒绝所有无 WHERE 的
 * {@code DELETE FROM t}。但 IAM 的两处清理**必须**清全表：
 *
 * | IT | 清理的表 |
 * |---|---|
 * | {@code IamServiceIT} | sys_user_role / sys_role_permission / sys_role_data_scope / sys_refresh_token / sys_audit_log / sys_role / sys_dept / sys_user |
 * | {@code IamSecurityChainIT} | 同上 8 张 |
 *
 * 原因：
 * 1. **IAM 是全局域**——角色/权限/部门的解析结果会被权限判定链全量消费。
 *    留任意一行历史数据（如某 role 仍带 data_scope），
 *    会让「无权限应被拒绝」的用例意外通过（假绿）。
 * 2. **IAM 表没有可用的测试前缀列**——不像业务表有 {@code model_key} /
 *    {@code page_key} 可以按前缀限定。
 *
 * ## 为什么不是「直接关掉闸门」
 *
 * 那样会连业务表的无 WHERE 清空一起放行。本类只在**明确的 IAM 表清单**上放行，
 * 其它任何无 WHERE 清空仍被拒绝。
 *
 * ## 为什么不用全局系统属性
 *
 * {@code -Dit.allow-full-table-delete=true} 作用于整个 JVM，
 * 会放行所有 IT 的所有无 WHERE 清空——粒度太粗。
 *
 * ## 用法
 *
 * 在 IT 的 {@code @BeforeAll} 里、真正清理之前调用：
 * <pre>
 * ItDbGuardFullClearAllow.forIamTables().forEach(sql -> jdbc.update(sql));
 * </pre>
 * 或更简单：直接调 {@code IamTableClear.clearAll(jdbc)}。
 */
public final class IamTableClear {

    /**
     * IAM 域的 8 张表，按**外键依赖倒序**（先清关联表，再清主表）。
     *
     * 顺序不能乱：sys_user_role 引用 sys_user/sys_role，
     * sys_role_data_scope 引用 sys_role，先清主表会违反外键。
     */
    private static final String[] IAM_TABLES_IN_ORDER = {
            "sys_user_role",
            "sys_role_permission",
            "sys_role_data_scope",
            "sys_refresh_token",
            "sys_audit_log",
            "sys_role",
            "sys_dept",
            "sys_user",
    };

    private IamTableClear() {}

    /**
     * 清空 IAM 8 张表（有意全表清空，已登记豁免）。
     *
     * @param jdbc 测试数据源
     */
    public static void clearAll(JdbcTemplate jdbc) {
        for (String table : IAM_TABLES_IN_ORDER) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    /** 表名清单（供测试断言顺序/完整性）。 */
    public static String[] tablesInOrder() {
        return IAM_TABLES_IN_ORDER.clone();
    }
}