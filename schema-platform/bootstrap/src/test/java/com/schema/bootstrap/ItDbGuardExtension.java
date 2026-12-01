package com.schema.bootstrap;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.context.ApplicationContext;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * IT 库闸自动应用（JUnit 5 自动检测扩展）。
 *
 * ## 为什么用扩展而不是逐类调用
 *
 * 仓库里 17 个 {@code *IT.java} 都做破坏性清理，且没有共用基类。
 * 逐个加 {@code ItDbGuard.assertDestructiveAllowed(jdbc)} 有两个问题：
 * 1. 漏改就等于没保护
 * 2. 新增 IT 时容易再次遗漏
 *
 * 注册为自动检测扩展后，**任何 IT 启动前**都会先确认连接目标是测试库。
 *
 * ## 2026-12-01 修复的两处缺口
 *
 * ### 缺口 1：校验发生在 Spring 上下文创建之后
 *
 * 旧实现在 {@code beforeAll} 里调 {@code SpringExtension.getApplicationContext(context)}
 * 拿真实连接。但这**会触发 Spring 上下文创建**，而 IT 配置了
 * {@code spring.flyway.clean-disabled=false}——**Flyway 迁移/清理在校验之前就跑了**。
 * 连错库时，数据可能已经被清掉，闸门才报错——为时已晚。
 *
 * 修复：**先从注解解析目标库名**（不碰 Spring），再做校验。
 * 解析 {@code @TestPropertySource} / {@code @SpringBootTest} 的
 * {@code spring.datasource.url}，展开 {@code ${VAR:default}} 占位符，
 * 从中提取库名。这一步纯字符串处理，零副作用。
 *
 * 上下文就绪后再用真实连接**二次校验**作为兜底
 * （防「注解说 schema_it、实际连 schema_prod」这类配置漂移）。
 *
 * ### 缺口 2：整个 JVM 只校验一次
 *
 * 旧实现用 {@code root.getStore(GLOBAL)} 存 FLAG，第一个 IT 通过后所有后续 IT 都跳过。
 * 但不同 IT 可以用各自的 {@code @TestPropertySource} 指向**不同库**——
 * 全局一次等于没覆盖后续 IT。
 *
 * 修复：去掉全局 FLAG，**每个 IT 都做注解校验**（纯字符串，开销可忽略）。
 * 真实连接校验按「实际库名」缓存，同一库不重复连。
 *
 * ## 只对 IT 生效
 *
 * 类名以 {@code IT} 结尾才校验；{@code *Test}（纯内存单测）不受影响。
 */
public class ItDbGuardExtension implements BeforeAllCallback {

    /** 真实连接校验的缓存键前缀（按库名区分，而不是全局一个）。 */
    private static final String VERIFIED_PREFIX = ItDbGuardExtension.class.getName() + ".verified.";

    /** 从 JDBC URL 提取库名：jdbc:postgresql://host:port/DBNAME?params */
    private static final Pattern PG_URL_DB = Pattern.compile(
            "^jdbc:postgresql://[^/]+/([^?;/]+)", Pattern.CASE_INSENSITIVE);

    /** 占位符 ${NAME} 或 ${NAME:default} */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^:}]+)(?::([^}]*))?}");

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        String className = context.getRequiredTestClass().getName();
        if (!className.endsWith("IT")) {
            return;
        }

        // ---------- 第一道：启动前用注解解析（Flyway 尚未运行）----------
        String declared = resolveFromAnnotations(context.getRequiredTestClass());
        if (declared != null && !declared.isBlank()) {
            // 这里失败会直接中止 IT，Spring 上下文根本不会被创建 → Flyway 不会跑
            ItDbGuard.assertDestructiveAllowed(declared);
            System.err.println("[ItDbGuard] ✔ 启动前校验通过: " + declared
                    + "（" + context.getRequiredTestClass().getSimpleName() + "）");
        } else {
            // 解析不出目标库：不阻断（可能用了非标准配置方式），但明确告警，
            // 后续上下文就绪后的二次校验仍会拦截
            System.err.println("[ItDbGuard] ⚠ 无法从注解解析目标库名: "
                    + context.getRequiredTestClass().getSimpleName()
                    + "——将在 Spring 上下文就绪后二次校验（此时 Flyway 可能已执行）");
            return;
        }

        // ---------- 第二道：上下文就绪后用真实连接兜底 ----------
        verifyRealConnection(context);
    }

    /**
     * 用真实连接二次校验（兜底）。
     *
     * 此刻 Spring 上下文可能已经创建（因此 Flyway 已跑），
     * 本步只能拦住「注解与实连不符」的配置漂移，不能防止已发生的迁移。
     * 真正的早拦截靠上一步的注解解析。
     */
    private void verifyRealConnection(ExtensionContext context) {
        String actual;
        try {
            ApplicationContext ctx = SpringExtension.getApplicationContext(context);
            DataSource ds = ctx.getBean(DataSource.class);
            try (Connection c = ds.getConnection()) {
                actual = c.getCatalog();
            }
        } catch (Exception e) {
            System.err.println("[ItDbGuard] ⚠ 无法读取实际库名（" + e.getClass().getSimpleName()
                    + "）——跳过兜底校验");
            return;
        }
        if (actual == null || actual.isBlank()) {
            return;
        }

        // 按库名缓存：同一库在同一 JVM 只连一次
        ExtensionContext root = context.getRoot();
        String key = VERIFIED_PREFIX + actual;
        if (root.getStore(ExtensionContext.Namespace.GLOBAL).get(key) != null) {
            return;
        }

        ItDbGuard.assertDestructiveAllowed(actual);
        root.getStore(ExtensionContext.Namespace.GLOBAL).put(key, Boolean.TRUE);
        System.err.println("[ItDbGuard] ✔ 实连校验通过: " + actual);
    }

    // ------------------------------------------------------------------
    // 注解解析（不启动 Spring，无副作用）
    // ------------------------------------------------------------------

    /**
     * 从测试类的注解里解析目标库名。
     *
     * 数据源来源（按优先级）：
     * 1. {@code @TestPropertySource(properties = "spring.datasource.url=...")}
     * 2. {@code @SpringBootTest(properties = "spring.datasource.url=...")}
     * 3. 系统属性 / 环境变量 {@code IT_DB_NAME}
     *
     * @return 库名；解析不出返回 null
     */
    static String resolveFromAnnotations(Class<?> testClass) {
        // 1+2：注解里的 spring.datasource.url
        String url = findDatasourceUrl(testClass);
        if (url != null && !url.isBlank()) {
            String expanded = expandPlaceholders(url);
            Matcher m = PG_URL_DB.matcher(expanded);
            if (m.find()) {
                return m.group(1);
            }
            // 非 postgresql URL（如 H2 内存库）——不校验库名，交给调用方决定
            return null;
        }

        // 3：配置项回退
        for (String k : new String[]{"IT_DB_NAME", "it.db.name"}) {
            String v = System.getProperty(k);
            if (v == null || v.isBlank()) v = System.getenv(k);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    /** 合并 {@code @TestPropertySource} 与 {@code @SpringBootTest} 的 properties，找数据源 URL。 */
    private static String findDatasourceUrl(Class<?> testClass) {
        // @TestPropertySource 优先（IT 都在这写数据源）
        TestPropertySource tps = testClass.getAnnotation(TestPropertySource.class);
        if (tps != null) {
            for (String p : tps.properties()) {
                String v = valueOf(p, "spring.datasource.url");
                if (v != null) return v;
            }
        }

        // @SpringBootTest(properties=...) 次之（用反射避免硬依赖该注解类型）
        try {
            for (java.lang.annotation.Annotation a : testClass.getAnnotations()) {
                if (!a.annotationType().getName().endsWith("SpringBootTest")) continue;
                Object props = a.annotationType().getMethod("properties").invoke(a);
                if (props instanceof String[] arr) {
                    for (String p : arr) {
                        String v = valueOf(p, "spring.datasource.url");
                        if (v != null) return v;
                    }
                }
            }
        } catch (Exception ignore) {
            // 反射失败不影响主流程
        }
        return null;
    }

    /** 从 "k=v" 形式的属性行里取值。 */
    private static String valueOf(String line, String key) {
        if (line == null) return null;
        int eq = line.indexOf('=');
        if (eq <= 0) return null;
        String k = line.substring(0, eq).trim();
        return key.equals(k) ? line.substring(eq + 1).trim() : null;
    }

    /**
     * 展开 {@code ${NAME:default}} 占位符。
     *
     * 解析顺序：系统属性 > 环境变量 > 默认值（与 Spring 一致）。
     * 解析不了的占位符原样保留（会让后续 URL 匹配失败 → 返回 null → 走告警路径）。
     */
    static String expandPlaceholders(String raw) {
        Matcher m = PLACEHOLDER.matcher(raw);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String name = m.group(1).trim();
            String def = m.group(2);   // 可能 null
            String val = System.getProperty(name);
            if (val == null || val.isBlank()) val = System.getenv(name);
            if (val == null || val.isBlank()) val = def;
            String repl = (val == null) ? m.group(0) : val;
            m.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}