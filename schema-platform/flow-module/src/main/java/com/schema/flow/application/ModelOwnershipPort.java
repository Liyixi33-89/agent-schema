package com.schema.flow.application;

/**
 * 模型归属校验端口（2026-11-30 阶段 1 冻结）。
 *
 * ## 为什么需要它
 * `meta_model` 与 `page_schema` 都**没有 app_id / model_id 外键**，
 * 2026-11-26 的 IT 全表清空把 `app` 表清掉后，残留模型的 `app_id`
 * 指向了不存在的应用——即「孤儿模型」。
 *
 * 这类模型的运行时入口已断（应用不存在，导航无法抵达），但接口仍可调用：
 * - `POST /api/records/{modelId}/{recordId}/flow/start` 仍能发起新实例
 * - `POST /api/pages/publish` 仍能为挂在孤儿模型上的页面发布新版本
 *
 * 继续放行只会制造更多「有实例、没归属」的数据，加重后续处置负担。
 *
 * ## 阶段 1 的边界（只做冻结，不做清理）
 * 本端口只回答「这个模型的归属是否完好」，用于**阻止新增**。
 * 它**不**：
 * - 修改任何已有实例的状态
 * - 影响已有待办的办理（`complete()` 不走本端口）
 * - 删除任何数据
 *
 * ## 为什么是端口
 * 应用/模型的归属查询在 metadata-module，而 flow-module 刻意保持零业务模块依赖
 * （pom 只有 platform-common）。因此这里只声明契约，
 * 实现由组合根（bootstrap）装配为 `ModelOwnershipAdapter`。
 *
 * ## 默认实现
 * 未接线时使用 {@link #ALLOW_ALL}——**仅用于本模块单测**。
 * bootstrap 必须装配真实实现，否则冻结不生效。
 */
public interface ModelOwnershipPort {

    /**
     * 模型归属是否完好（所属应用存在且未删除）。
     *
     * 实现方须确认：
     * 1. `meta_model` 存在该 id 且未软删
     * 2. 其 `app_id` 指向的 `app` 存在且 `deleted_at` 为空
     *
     * @param tenantId 当前租户
     * @param modelId  业务模型
     * @return true = 归属完好，允许发起/发布；false = 孤儿模型，拒绝
     */
    boolean isModelOwnershipIntact(long tenantId, long modelId);

    /**
     * 未接线时的降级实现：全部放行。
     *
     * ⚠️ 仅用于 flow-module 自身单元测试。bootstrap 必须装配真实实现
     * （见 `ModelOwnershipAdapter`），否则阶段 1 冻结等于未启用。
     */
    ModelOwnershipPort ALLOW_ALL = (tenantId, modelId) -> true;
}