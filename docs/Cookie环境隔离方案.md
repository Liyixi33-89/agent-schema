# Cookie 环境隔离方案（待实施）

> 状态：**方案确认阶段，尚未改动任何代码与线上**
> 依据：用户 2026-11-30 15:55 指出的三处缺陷 + 本人代码核实

---

## 一、已核实的缺陷（逐条验证，非推测）

### 缺陷 1：`SessionCookies.read()` 无法区分环境

`schema-platform/iam-module/.../SessionCookies.java:94-106`

```java
public static String read(HttpServletRequest req, String name) {
    Cookie[] cookies = req.getCookies();
    for (Cookie c : cookies) {
        if (name.equals(c.getName())) {
            return c.getValue();   // 第一个匹配就返回，不看 Path
        }
    }
}
```

Servlet API 的 `Cookie` 对象**不含 Path 属性**（Path 只用于浏览器发送时的匹配，服务端拿不到）。
因此同名 Cookie 并存时，后端无法判断读到的是哪套环境的值。

### 缺陷 2：前端 `csrfHeaderValue()` 忽略 cookiePath

`schema-frontend/packages/auth-sdk/src/index.ts:15`

```ts
const m = document.cookie.match(/(?:^|;\s*)schema_csrf=([^;]+)/);
```

硬编码 `schema_csrf` 并取第一个匹配值。
`envCookiePath()`（L25-34）定义完整，但**只被 `clearCsrfCookie()` 使用**，读取路径完全没用到。

浏览器 `document.cookie` 不暴露 Path，无法靠正则可靠判断来源——即使想按路径取也做不到。

### 缺陷 3：`clearCsrfCookie()` 会清掉主站 CSRF

`index.ts:42-48`

```ts
export function clearCsrfCookie(baseUrl = ''): void {
  const path = envCookiePath(baseUrl);
  document.cookie = `schema_csrf=; Max-Age=0; Path=${path}`;
  if (path !== '/') {
    document.cookie = 'schema_csrf=; Max-Age=0; Path=/';   // ← 破坏主站防伪状态
  }
}
```

验收登出会连带清掉 `Path=/` 的主站 csrf，与「各环境互不干扰」目标矛盾。

### 缺陷 4：localStorage 同源共享

| 键 | 用途 | 串扰影响 |
|---|---|---|
| `schema_tenant` | 租户路由头 `X-Tenant-Id` | 主站/验收共用，切换环境后租户错 |
| `schema_account` | 展示用账号名 | 显示错误账号（低危） |
| `seat:last-day-key` | 席位统计去重 | 跨环境互相抑制 |
| layoutDraftKey | 布局草稿 | 键含 tenantId/appId，风险较低 |

### 缺陷 5（待确认）：`access_token` 在 localStorage

`index.ts:164`

```ts
const token = typeof localStorage !== 'undefined' ? localStorage.getItem('access_token') : null;
```

这与 v0.4「前端零凭证存储 / HttpOnly Cookie」的定版原则不符。
需确认是否遗留代码路径（可能只在某个旧分支生效）。

---

## 二、推荐方案：同 IP 不同 Cookie 名

不改域名、不改端口，仅做**命名隔离**。

### 2.1 命名约定

| 环境 | access | refresh | csrf |
|---|---|---|---|
| 主站 | `schema_at` | `schema_rt` | `schema_csrf` |
| 验收 | `schema_accept_at` | `schema_accept_rt` | `schema_accept_csrf` |

### 2.2 后端改动

`SessionCookies` 由静态常量改为**按环境解析**：

```java
// 环境判定：由请求路径或配置决定
private static String prefix(HttpServletRequest req) {
    return isAcceptRequest(req) ? "schema_accept_" : "schema_";
}
```

需要覆盖的 5 个方法：

| 方法 | 改动 |
|---|---|
| `issue()` | 三枚 Cookie 名加前缀 + Path 按环境 |
| `issueCsrfOnly()` | 同上（仅 csrf） |
| `clear()` | 同上，且**只清当前环境** |
| `read()` | 按当前环境名读取（天然消除同名冲突） |
| `AuthController` 各处 | 传入请求上下文 |

### 2.3 前端改动

| 位置 | 改动 |
|---|---|
| `csrfHeaderValue()` | 接受环境参数，读对应 Cookie 名 |
| `clearCsrfCookie()` | **删除 `Path=/` 兜底清除**（缺陷 3） |
| `envCookiePath()` | 保留，用于签发校验 |
| `schema_tenant` → | `schema_accept_tenant`（验收环境） |
| `schema_account` → | 同上 |

### 2.4 nginx

`proxy_cookie_path / /accept/` 保留，但需核对：
- 新 Cookie 名是否也被正确重写 Path
- `proxy_cookie_flags` 的 `~^schema_(at|rt|csrf)$` 正则要覆盖新名

当前配置：
```nginx
proxy_cookie_path / /accept/;
proxy_cookie_flags ~^schema_(at|rt|csrf)$ nosecure;
```
→ 需改为 `~^schema_(accept_)?(at|rt|csrf)$`

### 2.5 迁移步骤

1. 发布新版本（前后端同时）
2. 清理验收旧路径 Cookie（**只清 `/accept/` 下的 `schema_*`，不碰主站**）
3. 旧验收会话失效，用户需重新登录

---

## 三、必须补的验证（用户指定）

| # | 场景 | 验证方式 |
|---|---|---|
| 1 | 双端同时登录，刷新/登出互不影响 | 两个浏览器上下文并行 |
| 2 | access 过期 + refresh 有效 → 刷新后请求成功 | 改 JWT TTL 缩短后测 |
| 3 | refresh 过期/撤销 → 跳登录，不循环重试 | 撤销后观察请求序列 |
| 4 | 旧 Cookie 残留 + 新旧名并存 → 行为确定 | 手工注入旧 Cookie 后测 |

另需明确（用户指出）：
> 当前是**滑动 7 天**，不能替代「连续登录最多几天」或「闲置多久退出」这两项要求。

若需要绝对会话期限/闲置期限，需另设机制（当前没有）。

---

## 四、不在本方案范围内

| 项 | 说明 |
|---|---|
| HTTPS | 不同名解决冲突，不解决 HTTP 明文风险，需单独安排 |
| 缩短有效期 | 用户明确不建议「用缩短有效期掩盖冲突」 |
| 清所有 Cookie | 同上，不是修复手段 |

---

## 五、待确认事项

1. **环境判定方式**：后端如何识别「这是验收请求」？
   - (a) 请求路径前缀 `/accept/`
   - (b) nginx 注入的请求头（如 `X-Env: accept`）
   - (c) 配置项（部署时区分）
2. **`access_token` localStorage 是否遗留**：需确认后决定是否一并清理
3. **发布方式**：一次 PR 双端改，还是后端先行（带兼容期）？

---

## 六、风险提示

- 前后端**必须同时发布**：只改后端则前端读不到新 Cookie 名，登录全崩
- 迁移会**强制所有验收用户重新登录**
- 生产环境不受影响（继续用 `schema_*`）