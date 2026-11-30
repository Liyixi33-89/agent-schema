package com.schema.page.application;

/**
 * 模型归属校验端口（2026-11-30 阶段 1 冻结）。
 *
 * ## 为什么需要它
 * `page_schema.model_id` **没有外键约束**。2026-11-26 的 IT 全表清空
 * 把 `app` / `meta_model` 表清掉后，残留页面的 `model_id` 指向了
 * 不存在的模型（或模型指向不存在的应用）。
 *
 * 这类页面的运行时入口已断（应用不存在，导航无法抵达），但接口仍可调用：
 * `POST /api/pages/publish` 仍能为它们发布新版本——
 * 继续放行只会制造「有发布记录、没归属」的数据。
 *
 * ## 阶段 1 的边界（只做冻结，不做清理）
 * 本端口回答「这个模型归属是否完好」，用于**阻止新的发布**。
 * 它**不**：修改已有发布记录、影响运行时读取已发布页面、删除任何数据。
 *
 * ## 为什么是端口
 * 应用/模型的归属查询在 metadata-module，page-module 不直接依赖它。
 * 实现由组合根（bootstrap）装配为 `ModelOwnershipAdapter`
 * （与 flow-module 的同名端口共用同一适配器逻辑）。
 *
 * ## 默认实现
 * 未接线时使用 {@link #ALLOW_ALL}——**仅用于本模块单测**。
 */
public interface ModelOwnershipPort {

    /**
     * 模型归属是否完好（所属应用存在且未删除）。
     *
     * @param tenantId 当前租户
     * @param modelId  业务模型
     * @return true = 归属完好，允许发布；false = 孤儿模型，拒绝
     */
    boolean isModelOwnershipIntact(long tenantId, long modelId);

    /**
     * 未接线时的降级实现：全部放行。
     *
     * ⚠️ 仅用于 page-module 自身单元测试。bootstrap 必须装配真实实现。
     */
    ModelOwnershipPort ALLOW_ALL = (tenantId, modelId) -> true;
}