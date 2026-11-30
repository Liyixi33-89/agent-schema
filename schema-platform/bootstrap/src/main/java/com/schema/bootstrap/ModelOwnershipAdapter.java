package com.schema.bootstrap;

import com.schema.flow.application.ModelOwnershipPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 模型归属校验适配器（2026-11-30 阶段 1 冻结）。
 *
 * 同时实现 flow-module 与 page-module 的同名端口——两者契约完全一致，
 * 一个 Bean 即可满足两处注入（Spring 按接口类型匹配，不会混淆）。
 *
 * ## 判定逻辑
 * ```
 * 模型存在（未软删） ∧ 模型所属 app 存在（未软删）  →  归属完好
 * ```
 * 缺任一条件即视为「孤儿模型」，拒绝新的发起/发布。
 *
 * ## 为什么直接查 SQL 而不走 ModelRepository
 * `ModelRepository` 只返回模型本体，不含「所属应用是否还在」——
 * 还得再查一次 app 表。而且 flow-module 调用时**必须**保证
 * 「查不到就拒绝」的语义（fail-closed），直接写一条 EXISTS 子查询
 * 最不容易出错，也避免跨模块调用链带来的异常差异。
 *
 * ## 为什么不用外键
 * 加外键需要先清理现有孤儿数据（会让加约束失败），而清理是阶段 4 的事。
 * 阶段 1 的目标是**先止血**：阻止新增，不碰存量。
 *
 * ## 安全开关
 * `flow.model-ownership.enabled`（默认 true）。关闭只给集成测试用——
 * FlowIT 等用假 modelId 验证引擎状态机，没有真实模型记录。
 */
@Component
public class ModelOwnershipAdapter implements ModelOwnershipPort,
        com.schema.page.application.ModelOwnershipPort {

    private static final Logger log = LoggerFactory.getLogger(ModelOwnershipAdapter.class);

    private final JdbcTemplate jdbc;
    private final boolean enabled;

    public ModelOwnershipAdapter(JdbcTemplate jdbc,
            @org.springframework.beans.factory.annotation.Value(
                    "${flow.model-ownership.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
        if (!enabled) {
            log.warn("⚠️ flow.model-ownership.enabled=false：孤儿模型冻结已关闭（仅限集成测试）");
        }
    }

    @Override
    public boolean isModelOwnershipIntact(long tenantId, long modelId) {
        if (!enabled) {
            return true;   // 仅集成测试：引擎状态机验证不关心真实模型归属
        }
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT count(*) FROM meta_model m "
                            + "JOIN app a ON a.id = m.app_id AND a.deleted_at IS NULL "
                            + "WHERE m.id = ? AND m.tenant_id = ? AND m.deleted_at IS NULL",
                    Integer.class, modelId, tenantId);
            boolean intact = n != null && n > 0;
            if (!intact) {
                // 区分「模型不存在」与「模型在但应用没了」——处置方式不同
                Integer exists = jdbc.queryForObject(
                        "SELECT count(*) FROM meta_model WHERE id = ? AND tenant_id = ? "
                                + "AND deleted_at IS NULL",
                        Integer.class, modelId, tenantId);
                if (exists != null && exists > 0) {
                    log.warn("孤儿模型拦截：model={} tenant={} 存在但所属应用已不存在"
                            + "——拒绝新发起/新发布（阶段 1 冻结）", modelId, tenantId);
                }
            }
            return intact;
        } catch (RuntimeException e) {
            // fail-closed：判定失败时宁可拒绝，也不放行可能越权的操作。
            // 但要区分「数据库故障」与「查无记录」——前者应上抛让上层可见。
            log.error("模型归属判定失败 model={} tenant={}——按拒绝处理", modelId, tenantId, e);
            return false;
        }
    }
}