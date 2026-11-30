package com.schema.iam.infrastructure.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 会话 Cookie 三件套（v0.4 定版，03BE §4.1）——**支持环境前缀隔离**（2026-11-30 P1）。
 *
 * ## 为什么需要环境前缀
 *
 * 主站与验收面**同 IP 同端口**（`/` vs `/accept/`），原名都叫 `schema_at` /
 * `schema_rt` / `schema_csrf`，只有 Path 不同。浏览器发请求到 `/accept/api/xxx` 时，
 * Path=/ 与 Path=/accept/ 两枚同名 Cookie **会同时上报**：
 *
 * ```
 * Cookie: schema_csrf=<生产值>; schema_at=<生产token>; schema_csrf=<验收值>; ...
 * ```
 *
 * 而 `read()` 只能取第一个匹配——**Servlet API 的 Cookie 对象不含 Path**，
 * 服务端无法判断读到的是哪套环境的值。实测后果：
 * - 先登录 `/admin/` 再开 `/accept/designer/` → 登录失败
 * - 验收登出会连带清掉主站的 CSRF
 *
 * ## 解法：环境前缀
 *
 * | 环境 | 前缀 | 实际 Cookie 名 |
 * |---|---|---|
 * | 主站（默认） | `schema` | `schema_at` / `schema_rt` / `schema_csrf` |
 * | 验收 | `schema_accept` | `schema_accept_at` / `schema_accept_rt` / `schema_accept_csrf` |
 *
 * 前缀由**部署配置**决定（`schema.session.cookie-prefix`），不识别请求头或路径——
 * nginx 的 `rewrite` 会让后端看到的路径与主站相同，`X-Env` 等头也不应决定认证环境。
 *
 * ## 为什么用静态可变配置而非构造注入
 *
 * 本类被 40+ 处静态调用（`CsrfFilter` / `JwtAuthFilter` / `AuthController` / 各 IT）。
 * 改成实例 Bean 会波及全部调用点，且 JwtAuthFilter 是 Servlet Filter，
 * 拿 Bean 需要额外装配。因此改为**启动时一次性绑定**的静态前缀
 * （`CookiePrefixBinder` 在 Spring 启动时调用 `bindPrefix`），
 * 之后所有静态方法读取该前缀。
 *
 * 启动后不再变更，无并发风险。若未绑定，默认 `schema`（主站行为）。
 */
public final class SessionCookies {

    /** 允许的前缀白名单——只接受部署配置的受控值（启动时校验）。 */
    private static final java.util.Set<String> ALLOWED_PREFIXES =
            java.util.Set.of("schema", "schema_accept");

    /** 当前环境前缀（启动时绑定，默认主站）。 */
    private static volatile String prefix = "schema";

    /**
     * 绑定环境前缀（仅启动时调用一次）。
     *
     * @param value 部署配置值（`schema` 或 `schema_accept`）
     * @throws IllegalArgumentException 不在白名单内
     */
    public static void bindPrefix(String value) {
        String v = value == null ? "" : value.trim();
        if (!ALLOWED_PREFIXES.contains(v)) {
            throw new IllegalArgumentException(
                    "非法的 session cookie 前缀 '" + value + "'，允许值: " + ALLOWED_PREFIXES);
        }
        prefix = v;
    }

    /** 当前前缀（测试与自检用）。 */
    public static String currentPrefix() {
        return prefix;
    }

    // ---------- Cookie 名（随前缀变化）----------

    public static String at() {
        return prefix + "_at";
    }

    public static String rt() {
        return prefix + "_rt";
    }

    public static String csrf() {
        return prefix + "_csrf";
    }

    // ---------- 兼容旧的静态常量引用（值为主站默认名）----------
    // ⚠️ 这些常量只用于「主站默认名」的语义场景（如测试里的固定断言）。
    //    运行时代码必须用 at()/rt()/csrf() 方法，否则前缀不生效。
    public static final String AT = "schema_at";
    public static final String RT = "schema_rt";
    public static final String CSRF = "schema_csrf";

    /**
     * CSRF/会话 cookie 是否带 {@code Secure} 属性。
     *
     * 默认 true（生产必须 HTTPS）。仅当显式设置 {@code COOKIE_INSECURE=1} 降级——
     * 该变量只应出现在临时 HTTP 环境。降级后 cookie 可被明文嗅探。
     */
    private static final boolean SECURE = !"1".equals(System.getenv("COOKIE_INSECURE"));

    private static String secureAttr() {
        return SECURE ? "Secure; " : "";
    }

    /** 当前是否处于降级模式（测试与运维自检用）。 */
    public static boolean isInsecureCookieMode() {
        return !SECURE;
    }

    public static final long AT_MAX_AGE = JwtCodec.ACCESS_TTL_SECONDS;       // 2h
    public static final long RT_MAX_AGE = JwtCodec.REFRESH_TTL_SECONDS;     // 7d

    /** refresh 短窗口重放容忍（03BE §4.1 并发刷新——多标签不误踢）。 */
    public static final long REFRESH_TOLERANCE_SECONDS = 10;

    private SessionCookies() {
    }

    /** 登录/刷新/改密：滚动签发三件套（响应体不返回 token——前端零凭证存储）。 */
    public static void issue(HttpServletResponse resp, String accessToken, String refreshToken,
            String csrfValue) {
        set(resp, at(), accessToken, AT_MAX_AGE,
                "HttpOnly; " + secureAttr() + "SameSite=Lax; Path=/");
        set(resp, rt(), refreshToken, RT_MAX_AGE,
                "HttpOnly; " + secureAttr() + "SameSite=Strict; Path=/api/auth");
        set(resp, csrf(), csrfValue, RT_MAX_AGE,
                secureAttr() + "SameSite=Lax; Path=/");
    }

    /** 匿名 csrf 签发（登录页加载 GET /api/auth/csrf——登录 CSRF 防护，未绑定会话）。 */
    public static void issueCsrfOnly(HttpServletResponse resp, String csrfValue) {
        set(resp, csrf(), csrfValue, RT_MAX_AGE, secureAttr() + "SameSite=Lax; Path=/");
    }

    /**
     * 登出：三枚 Max-Age=0 清除（属性与签发一致——不一致清除失效）。
     *
     * ⚠️ 只清**当前环境**的 Cookie 名。因前缀不同，验收登出不会波及主站，
     * 反之亦然——这正是本次 P1 修复的核心目标之一。
     */
    public static void clear(HttpServletResponse resp) {
        set(resp, at(), "", 0, "HttpOnly; " + secureAttr() + "SameSite=Lax; Path=/");
        set(resp, rt(), "", 0, "HttpOnly; " + secureAttr() + "SameSite=Strict; Path=/api/auth");
        set(resp, csrf(), "", 0, secureAttr() + "SameSite=Lax; Path=/");
    }

    private static void set(HttpServletResponse resp, String name, String value, long maxAge,
            String attrs) {
        // 手写 Set-Cookie（不走 jakarta Cookie API——SameSite 属性标准 API 不支持）
        resp.addHeader("Set-Cookie", name + "=" + value + "; Max-Age=" + maxAge + "; " + attrs);
    }

    /**
     * 读 cookie 值（缺 null）。
     *
     * 按**当前环境前缀**读取，因此不会误取另一环境的同名 Cookie
     * （前缀不同 → 名字不同 → 天然不冲突）。
     */
    public static String read(HttpServletRequest req, String name) {
        Cookie[] cookies = req.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }

    /** 按当前前缀读 access token（便捷方法）。 */
    public static String readAccessToken(HttpServletRequest req) {
        return read(req, at());
    }

    /** 按当前前缀读 refresh token（便捷方法）。 */
    public static String readRefreshToken(HttpServletRequest req) {
        return read(req, rt());
    }

    /** 按当前前缀读 CSRF（便捷方法）。 */
    public static String readCsrf(HttpServletRequest req) {
        return read(req, csrf());
    }

    /** 随机 csrf 值（128bit——Base64URL 22 字符）。 */
    public static String newCsrfValue() {
        byte[] bytes = new byte[16];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}