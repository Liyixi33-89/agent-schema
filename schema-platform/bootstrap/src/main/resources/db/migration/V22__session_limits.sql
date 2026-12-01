-- V22: 会话期限（2026-12-01）
--
-- ## 为什么需要
--
-- 当前 refresh token 是**滑动 7 天**：每次刷新重置 7 天。
-- 用户只要每 7 天活跃一次，就能永久保持登录，没有任何硬上限。
--
-- 用户要求补两项目前缺失的能力：
--   1. **绝对期限**（12h）：从首次登录起算，到期强制重新认证
--   2. **闲置期限**（30min）：从最后一次活动起算，超时登出
--
-- 绝对期限用现有的 `created_at` 即可计算，不需要新列。
-- 闲置期限需要 `last_used_at`（每次刷新时更新）。
--
-- ## 为什么可为空
--
-- 存量 token 没有记录过最后活动时间。NULL 表示「未知」——
-- 后端按「视为刚刚用过」处理（不因迁移而把在线用户全部踢下线），
-- 但绝对期限仍按 `created_at` 生效。
--
-- ## 与 expires_at 的关系
--
-- `expires_at` 是滑动期限（每次刷新重置），`last_used_at` 是最后活动时间。
-- 两者语义不同，不可互相替代：
--   expires_at   告诉 DB「这行什么时候该删」
--   last_used_at 告诉业务「用户多久没操作了」
--
-- 实际生效期限 = min(last_used_at + idle_ttl, created_at + absolute_ttl, expires_at)

ALTER TABLE sys_refresh_token
    ADD COLUMN IF NOT EXISTS last_used_at TIMESTAMPTZ;

COMMENT ON COLUMN sys_refresh_token.last_used_at IS
    '最后一次刷新时间（闲置期限计算基准；NULL = 迁移前的存量行，视为刚用过）';

-- 索引：闲置期限扫描需要「按用户 + 最后活动时间」筛选。
-- 部分索引只含未吊销行——已吊销的不参与闲置判定。
CREATE INDEX IF NOT EXISTS idx_refresh_last_used
    ON sys_refresh_token (user_id, last_used_at)
    WHERE revoked = false;