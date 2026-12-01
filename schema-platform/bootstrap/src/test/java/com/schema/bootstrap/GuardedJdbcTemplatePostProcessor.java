package com.schema.bootstrap;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.cglib.proxy.Enhancer;
import org.springframework.cglib.proxy.MethodInterceptor;
import org.springframework.cglib.proxy.MethodProxy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.util.Set;

/**
 * 让所有 {@code JdbcTemplate} 的写操作统一过闸（2026-12-01，缺口 3 修复）。
 *
 * ## 要解决什么
 *
 * {@link ItDbGuard#assertScopedStatement(String)} 早就写好了，
 * 但**只在自测里被调用**——130 处真实的 IT 清理（分布 18 个 {@code *IT}）
 * 一个都没接线。这道闸从来没生效过。
 *
 * 逐个改 130 处不现实（新增 IT 会漏）。因此改成**在 JdbcTemplate 层面拦截**：
 * 用 {@link BeanPostProcessor} 把容器里的 {@code JdbcTemplate} 换成 CGLIB 子类，
 * 所有 {@code update} / {@code execute} / {@code batchUpdate} 先过
 * {@code assertScopedStatement}。
 *
 * ## 为什么用 CGLIB 而不是 java.lang.reflect.Proxy
 *
 * {@code JdbcTemplate} 是**类**不是接口，`Proxy` 只能代理接口——
 * 首次尝试时直接抛 `IllegalArgumentException: JdbcTemplate is not an interface`。
 *
 * Spring 6.2 已把 CGLIB 内联到 `spring-core`（`org.springframework.cglib`），
 * 且 `JdbcTemplate` 与三个目标方法都**非 final**（已实测），因此可安全生成子类。
 *
 * ## 为什么用 BeanPostProcessor
 *
 * - 20 个 IT 都用 `@Autowired JdbcTemplate`，无共同基类
 * - 加 `@TestConfiguration` 要每个 IT 显式 import，必然漏
 * - BeanPostProcessor 对所有 Spring 上下文自动生效，零侵入
 *
 * ## 只影响测试
 *
 * 本类位于 `src/test/`，不会打进生产 jar。
 *
 * ## 只包装「允许破坏性操作」的库
 *
 * 真实库（schema_prod 等）本就该由 `ItDbGuardExtension` 拒绝，
 * 这里不包装也不降低安全性；不包装还能避免在只读场景引入额外开销。
 */
@Component
public class GuardedJdbcTemplatePostProcessor implements BeanPostProcessor {

    /** 需要过闸的方法名（都接受 SQL 作为第一个 String 参数）。 */
    private static final Set<String> GUARDED = Set.of("update", "execute", "batchUpdate");

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (!(bean instanceof JdbcTemplate jdbc)) {
            return bean;
        }

        String dbName;
        try {
            dbName = jdbc.queryForObject("SELECT current_database()", String.class);
        } catch (Exception e) {
            // 读不到库名：保守也包装（宁可多拦截）
            return wrap(jdbc, null);
        }

        if (dbName == null || !ItDbGuard.isDestructiveAllowed(dbName)) {
            // 非测试库不包装——闸门拒绝应发生在 ItDbGuardExtension，此处不越权
            return bean;
        }
        return wrap(jdbc, dbName);
    }

    /** 用 CGLIB 生成 JdbcTemplate 子类，拦截写操作。 */
    private Object wrap(JdbcTemplate target, String dbName) {
        Enhancer enhancer = new Enhancer();
        enhancer.setSuperclass(JdbcTemplate.class);
        enhancer.setCallback(new GuardInterceptor(target, dbName));
        // 用目标实例的类加载器（容器里已加载过 JdbcTemplate）
        enhancer.setClassLoader(target.getClass().getClassLoader());
        // 不调用 JdbcTemplate 的构造器（避免重新初始化 DataSource）
        enhancer.setUseFactory(false);
        return enhancer.create();
    }

    /** 拦截器：写操作前过闸，其余原样转发给原实例。 */
    private static final class GuardInterceptor implements MethodInterceptor {
        private final JdbcTemplate target;
        private final String dbName;

        GuardInterceptor(JdbcTemplate target, String dbName) {
            this.target = target;
            this.dbName = dbName;
        }

        @Override
        public Object intercept(Object obj, Method method, Object[] args, MethodProxy proxy)
                throws Throwable {
            if (GUARDED.contains(method.getName()) && args != null) {
                for (Object a : args) {
                    if (a instanceof String sql) {
                        ItDbGuard.assertScopedStatement(sql);
                        break;   // 只检查第一个 String 参数（即 SQL）
                    }
                }
            }
            // 转发到**原实例**，不是代理的 super——保持原有连接/事务语义
            try {
                return method.invoke(target, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause() == null ? e : e.getCause();
            }
        }
    }
}