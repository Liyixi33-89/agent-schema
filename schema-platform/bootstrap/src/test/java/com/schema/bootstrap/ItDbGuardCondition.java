package com.schema.bootstrap;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * IT 库闸的**前置**校验（2026-12-01，缺口 1 修复）。
 *
 * ## 为什么必须是 ExecutionCondition 而不是 BeforeAllCallback
 *
 * 之前的实现用 {@code BeforeAllCallback.beforeAll}，实测发现它的执行时机
 * **晚于** Spring 上下文创建——Flyway 已经跑完才校验，为时已晚。
 * 端到端验证：配错到 {@code schema_prod} 的 IT 仍然启动了 Flyway。
 *
 * {@code ExecutionCondition.evaluateExecutionCondition} 在**测试类被评估**阶段执行，
 * 早于任何生命周期回调。实测时序（探针记录）：
 *
 * ```
 * Condition 触发    12:36:07.998   ← 此处 context 为空（IllegalStateException）
 * Flyway 启动       12:36:12.550   ← 晚 4.5 秒
 * ```
 *
 * 因此在本类里做「解析库名 + 校验」，能在 Flyway 之前中止测试。
 *
 * ## 与 ItDbGuardExtension 的分工
 *
 * | 扩展 | 时机 | 作用 |
 * |---|---|---|
 * | **本类**（Condition） | 评估阶段 | 解析注解 → 拒绝错误库；**这是真正的早拦截** |
 * | `ItDbGuardExtension` | beforeAll | 真实连接兜底（防注解与实际不符） |
 * | `GuardedJdbcTemplatePostProcessor` | 每次 SQL | 语句级（无 WHERE 清空） |
 *
 * 三层互补：本类防「连错库」，Extension 防「注解与实连不符」，
 * PostProcessor 防「连对了库但写了危险语句」。
 *
 * ## 只对 IT 生效
 *
 * 类名以 {@code IT} 结尾才校验；{@code *Test}（纯内存单测）不受影响。
 *
 * ## 解析不出的处理
 *
 * 若注解里没有可解析的数据源配置（如 H2 内存库、或用了非标准配置方式），
 * 本类**不阻断**——返回 enabled，由后续两层兜底。
 * 强行阻断会误伤合法的非 PG 测试。
 */
public class ItDbGuardCondition implements ExecutionCondition {

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        Class<?> testClass = context.getRequiredTestClass();

        // 只校验 *IT（*Test 是纯单测，不碰真实库）
        if (!testClass.getName().endsWith("IT")) {
            return ConditionEvaluationResult.enabled("非 IT 类，跳过库闸");
        }

        String db;
        try {
            db = ItDbGuardExtension.resolveFromAnnotations(testClass);
        } catch (RuntimeException e) {
            // 解析本身出错不应阻断——交给后续兜底
            return ConditionEvaluationResult.enabled(
                    "无法解析目标库（" + e.getClass().getSimpleName() + "），跳过前置校验");
        }

        if (db == null || db.isBlank()) {
            // 解析不出（非 PG / 非标准配置）：不阻断，后续兜底
            return ConditionEvaluationResult.enabled("未声明数据源，跳过前置校验");
        }

        if (ItDbGuard.isDestructiveAllowed(db)) {
            return ConditionEvaluationResult.enabled("库闸通过: " + db);
        }

        // 🔴 关键：在这里 disable 会在 Spring 上下文创建之前中止，
        //    因此 Flyway 不会跑
        return ConditionEvaluationResult.disabled(
                "IT 防误伤闸：拒绝在库 '" + db + "' 上执行集成测试。\n"
                        + "  该库不在测试白名单内（允许 *_it / *_test）。\n"
                        + "  这类 IT 含破坏性清理（DELETE/TRUNCATE/DROP），\n"
                        + "  在真实库上会抹掉业务数据——2026-11-25 验收库因此丢过 112 个页面。\n"
                        + "  请把 IT_DB_NAME / spring.datasource.url 指向专用测试库。");
    }
}