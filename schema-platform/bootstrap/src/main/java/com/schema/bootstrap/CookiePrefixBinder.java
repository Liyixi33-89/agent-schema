package com.schema.bootstrap;

import com.schema.iam.infrastructure.security.SessionCookies;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import jakarta.annotation.PostConstruct;

/**
 * 会话 Cookie 前缀绑定（2026-11-30 P1）。
 *
 * ## 作用
 *
 * 把部署配置 `schema.session.cookie-prefix` 写入 {@link SessionCookies}，
 * 让主站与验收面使用**不同的 Cookie 名**，从根本上消除同名冲突。
 *
 * | 部署环境 | 配置值 | Cookie 名 |
 * |---|---|---|
 * | 主站 | `schema`（默认） | `schema_at` / `schema_rt` / `schema_csrf` |
 * | 验收 | `schema_accept` | `schema_accept_at` / `schema_accept_rt` / `schema_accept_csrf` |
 *
 * ## 为什么由配置决定，而不是识别请求
 *
 * 用户明确要求：**部署配置 > 请求头/路径**。原因：
 * 1. nginx 用 `rewrite ^/accept(/api/.*)$ $1` 去掉前缀后，
 *    后端看到的路径与主站**完全相同**，靠路径判断不可靠。
 * 2. `X-Env` 之类的请求头可被客户端伪造——不能用它决定认证环境。
 * 3. 配置来自受控部署环境（systemd `EnvironmentFile`），启动时校验白名单值。
 *
 * ## 启动即校验
 *
 * `SessionCookies.bindPrefix` 只接受 `schema` / `schema_accept`，
 * 其它值直接抛异常让服务起不来——**配置错了宁可起不来，也不要静默用错前缀**
 * （用错前缀会导致登录全崩，比启动失败更难排查）。
 *
 * ## 配置位置
 *
 * - 生产：`/etc/schema-platform.env` 里加 `SESSION_COOKIE_PREFIX=schema`
 * - 验收：`/etc/schema-accept.env` 里加 `SESSION_COOKIE_PREFIX=schema_accept`
 *
 * Spring 的 `${SESSION_COOKIE_PREFIX:schema}` 会读环境变量，
 * 未设置时回落 `schema`（主站默认，向后兼容）。
 */
@Configuration
public class CookiePrefixBinder {

    private static final Logger log = LoggerFactory.getLogger(CookiePrefixBinder.class);

    private final String prefix;

    public CookiePrefixBinder(
            @Value("${schema.session.cookie-prefix:${SESSION_COOKIE_PREFIX:schema}}") String prefix) {
        this.prefix = prefix;
    }

    @PostConstruct
    void bind() {
        SessionCookies.bindPrefix(prefix);
        log.info("会话 Cookie 前缀已绑定: '{}'（实际名: {}/{}/{}）",
                SessionCookies.currentPrefix(),
                SessionCookies.at(), SessionCookies.rt(), SessionCookies.csrf());
    }
}