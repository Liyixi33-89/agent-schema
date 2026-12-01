package com.schema.bootstrap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 第二道闸的 IAM 豁免规则（2026-12-01，缺口 3 配套）。
 *
 * 验证：IAM 8 表放行、其它表仍拒绝、表名解析正确。
 */
class ItDbGuardIamExemptTest {

    @Test
    @DisplayName("🔴 IAM 8 张表的无 WHERE 清空被放行")
    void iamTablesAllowed() {
        for (String t : IamTableClear.tablesInOrder()) {
            String sql = "DELETE FROM " + t;
            // 不抛异常即为放行
            ItDbGuard.assertScopedStatement(sql);
        }
    }

    @Test
    @DisplayName("🔴 非 IAM 表的无 WHERE 清空仍被拒绝")
    void otherTablesStillRejected() {
        for (String sql : new String[]{
                "DELETE FROM app",
                "DELETE FROM meta_model",
                "DELETE FROM page_schema",
                "DELETE FROM ops_notice",
                "DELETE FROM flow_definition",
        }) {
            try {
                ItDbGuard.assertScopedStatement(sql);
                throw new AssertionError("应被拒绝但放行了: " + sql);
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains("无 WHERE 的全表清空"),
                        "应为本闸的拒绝消息: " + sql);
            }
        }
    }

    @Test
    @DisplayName("IAM 表清单顺序正确（外键依赖倒序）")
    void iamOrderCorrect() {
        String[] t = IamTableClear.tablesInOrder();
        assertTrue(indexOf(t, "sys_user_role") < indexOf(t, "sys_user"),
                "sys_user_role 必须先于 sys_user（外键依赖）");
        assertTrue(indexOf(t, "sys_role_data_scope") < indexOf(t, "sys_role"),
                "sys_role_data_scope 必须先于 sys_role");
        assertTrue(indexOf(t, "sys_user_role") < indexOf(t, "sys_role"),
                "sys_user_role 必须先于 sys_role");
        assertEquals(8, t.length, "IAM 表应为 8 张");
    }

    @Test
    @DisplayName("表名解析：支持 schema 前缀与引号")
    void tableNameParsing() {
        assertEquals("sys_user", ItDbGuard.wipedTable("DELETE FROM sys_user"));
        assertEquals("sys_user", ItDbGuard.wipedTable("delete from sys_user"));
        assertEquals("sys_user", ItDbGuard.wipedTable("DELETE FROM public.sys_user"));
        assertEquals("sys_user", ItDbGuard.wipedTable("DELETE FROM \"sys_user\""));
        assertEquals("sys_user", ItDbGuard.wipedTable("TRUNCATE TABLE sys_user"));
        assertEquals("sys_user", ItDbGuard.wipedTable("  DELETE  FROM  sys_user  "));
        // wipedTable 只解析表名，不判断是否为「无 WHERE」——那是 isFullTableWipe 的职责
        assertEquals("sys_user", ItDbGuard.wipedTable("DELETE FROM sys_user WHERE id=1"));
        // 非清空语句才返回 null
        assertEquals(null, ItDbGuard.wipedTable("SELECT * FROM sys_user"));
        assertEquals(null, ItDbGuard.wipedTable("INSERT INTO sys_user VALUES (1)"));
        assertEquals(null, ItDbGuard.wipedTable(null));
    }

    @Test
    @DisplayName("带 WHERE 的 IAM 清理也放行（本来就不该拦）")
    void iamWithWhereAllowed() {
        ItDbGuard.assertScopedStatement("DELETE FROM sys_user WHERE account = 'x'");
    }

    @Test
    @DisplayName("大小写与空白容错")
    void caseAndWhitespaceTolerance() {
        ItDbGuard.assertScopedStatement("delete from SYS_USER");
        ItDbGuard.assertScopedStatement("TRUNCATE TABLE sys_user");
        ItDbGuard.assertScopedStatement("  DELETE FROM sys_user  ");
    }

    @Test
    @DisplayName("IAM 表以外的相似名不被误放行")
    void similarNamesNotExempted() {
        for (String sql : new String[]{
                "DELETE FROM sys_user_backup",
                "DELETE FROM sys_user_log",
                "DELETE FROM sys_users",
        }) {
            try {
                ItDbGuard.assertScopedStatement(sql);
                throw new AssertionError("不应放行: " + sql);
            } catch (IllegalStateException e) {
                // 预期
            }
        }
    }

    @Test
    @DisplayName("显式开关能放行任意表（应急路径仍可用）")
    void explicitOverrideWorks() {
        System.setProperty("it.allow-full-table-delete", "true");
        try {
            ItDbGuard.assertScopedStatement("DELETE FROM app");   // 不抛
        } finally {
            System.clearProperty("it.allow-full-table-delete");
        }
    }

    private static int indexOf(String[] arr, String v) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equals(v)) return i;
        }
        return -1;
    }
}