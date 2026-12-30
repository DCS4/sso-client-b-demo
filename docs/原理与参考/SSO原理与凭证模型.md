# SSO 原理与凭证模型

> 本文回答“为什么这样设计、每个凭证到底是什么、谁在什么时候用它”。按协议接口查字段见 [SSO 协议摘要](SSO协议摘要.md)；配置与地址规则见 [配置与访问地址](配置与访问地址.md)；按步骤动手改造见 [SSO 接入改造分步指南](../外部系统接入/SSO接入改造分步指南.md)。

适用范围：普通单点登录 `SSO_ONLY`、页面受控 `PAGE_CONTROLLED`、平台维护外部账号绑定三种模式。文中路径与配置默认值对应本仓库示例客户端 `sso-client-demo` 和平台认证服务 `sac-module-sso`；现场部署请以实际环境覆盖的配置为准。

---

## 一、核心概念与凭证模型

这套体系里有**三个参与方、两类会话、多种凭证**。最容易混淆的是 `SSO_SID`、`access_token`、本地令牌、客户端会话 Cookie——它们由不同方产生、存在不同位置、证明不同的事。

### 1. 三个参与方

| 参与方 | 角色 | 持有的关键数据 |
| --- | --- | --- |
| **浏览器** | 用户的代理；唯一能按 Cookie 作用域自动携带平台 Cookie 的一方 | `SSO_SID`（平台主机名下 Cookie）、客户端会话 Cookie（示例 `B_DEMO_SESSION`） |
| **客户端后端（B）** | 业务系统：保管客户端密钥、兑换并保存用户令牌、校验后决定是否放行 | `client_id` / `client_secret`、`HttpSession` 中的本地令牌（`StoredToken`）、`state` 登录事务、`UserInfo`、`localUserId` |
| **平台认证服务（SSO）** | 唯一权威：签发授权码与令牌、校验会话与权限、撤销 | Redis：全局会话 `sso:session:<sid>`、一次性 `code`、`pending`、令牌 SHA-256 指纹、令牌族元数据、禁用门禁 |

门户前端只是统一登录页；用户在门户登录成功后，由门户后端（`LoginController.attachSsoSession()`）调用回环接口 `/internal/sso/beginSession` 建立全局会话，并在登录响应里下发 `SSO_SID`。

### 2. 凭证总表

| 凭证 | 谁产生 | 存在哪里（关键属性） | 谁使用 / 校验 | 默认寿命 | 失效 / 清除后 |
| --- | --- | --- | --- | --- | --- |
| **`SSO_SID`**（平台全局会话 Cookie） | SSO 创建全局会话（`sid` 为 32 位随机 hex）；门户 `/sys/login` 响应用 `Set-Cookie` 写入 | 浏览器 Cookie，**平台主机名下**；`Path=/oauth2Server/oauth2; HttpOnly; SameSite=Lax`，无 `Domain`（host-only，端口无关）；服务端数据在 Redis `sso:session:<sid>` | **只有 SSO 服务**：`/authorize`、`GET /logout` 通过 `SsoCookie.readSid()` 读取 | 空闲 30 分钟、最长 4 小时（可配置）；每次 `/authorize` 校验会滑动续期 | `/authorize` 视为“无活跃 SSO 会话”，302 门户登录页；所有接入系统同时受影响 |
| **`code`**（授权码） | SSO `/authorize` 或 `/internal/sso/beginSession` 签发 | 浏览器回调地址栏；服务端 Redis `sso:code:<code>`，绑定 `sid`、`sub`、`client_id`、`redirect_uri`、`state`、`page_code` | 客户端后端 `POST /token` 兑换 | **60 秒、一次性** | 超时/重复使用 → `invalid_grant` |
| **`state`**（登录事务） | 客户端后端 `LoginStateStore.begin()` 生成（16–512 位随机串） | 客户端 `HttpSession`；同时出现在 `/authorize` URL 上 | 客户端回调 `states.consume()` 校验并删除 | 客户端事务 10 分钟、最多 16 条（多标签页） | 不存在/过期/已使用 → 客户端 400「登录事务不存在、过期或已使用」 |
| **`pending`**（平台待办授权） | SSO 在 `/authorize` 发现无活跃会话时保存 | Redis `sso:pending:<pendingId>`；作为 `_sso` 参数带到门户登录页 | SSO `beginSession` 登录后取出并消费 | **10 分钟、一次性**；同一 `client_id + state` 无会话重试超 3 次返回 `too_many_attempts` | 过期/已用 → 登录后只建全局会话、不回跳客户端，需要重新发起 |
| **`access_token` / `refresh_token`** | SSO `POST /token` 签发，每次签发新建一个 Token family | Redis **只存 SHA-256 指纹**作 key（`sso:access-token:<hash>`、`sso:refresh-token:<hash>`）及 `sso:family-meta:<familyId>` 等元数据；**明文只出现在 `/token` 响应**，由客户端后端保存 | 客户端后端：`/checkAccessToken`、`/getUserInfoByOauth2`、`POST /logout`；`refresh_token` 仅用于刷新 | access 2 小时、refresh 30 天；且都**不超过所属全局会话的寿命** | access 失效 → 校验返回 HTTP 200 + `code=500`；refresh 失效或重放 → 整个 family 撤销；客户端清本地令牌并重新授权 |
| **本地令牌**（客户端内的 `StoredToken`） | 客户端后端把 `/token` 响应组装后保存 | 客户端 `HttpSession`（`PageTokenStore`）：普通 SSO 全系统一个键 `__SSO_ONLY__`；页面受控每个 `page_code` 各一组 | 客户端 `PageAccessService` | 随客户端会话（默认 30 分钟空闲超时）；退出/换用户时清空 | 会话里没有本地令牌 → 302 去授权；客户端首页“有效访问令牌数”数的是它 |
| **客户端会话 Cookie**（示例 `B_DEMO_SESSION`，非令牌） | 客户端后端创建 `HttpSession` 时下发 | 浏览器 Cookie，**客户端主机名下**；`HttpOnly; SameSite=Lax`（HTTPS 下加 `Secure`） | 客户端容器据此找到 `HttpSession` | 客户端会话默认 30 分钟 | 客户端视为未登录，重新走授权；`SSO_SID` 还在则免密回来 |
| **`client_id` / `client_secret`** | 平台管理端创建或重置客户端时生成 | `client_secret` 只在客户端后端；`client_id` 可公开 | 客户端后端调 `/token`、`/checkAccessToken`、`/getUserInfoByOauth2`、`POST /logout`、`GET /logout`（仅 `client_id`）时证明“我是这个客户端” | 长期，直到重置密钥 | HTTP 401「客户端认证失败」 |

### 3. `SSO_SID` 深入：为什么它是“全局登录”的核心

**它是什么**：只是一个 32 位随机十六进制会话号，不是 JWT、本身不含任何用户信息。真正的全局会话在 SSO 的 Redis：

- `sso:session:<sid>` → `{ sid, sub, username, authTime, lastActiveAt, absoluteExpiresAt }`
- `sso:user-sessions:<sub>` → 该用户全部活跃 SID 索引（踢人/禁用时遍历）
- `sso:subject-disabled:<sub>` → 用户禁用门禁，与创建会话使用同一原子脚本防止“禁用后仍能建会话”

**谁写入、写成什么**（`jeecg-module-system/.../LoginController.attachSsoSession()`）：

```text
Set-Cookie: SSO_SID=<sid>; Path=/oauth2Server/oauth2; Max-Age=<剩余秒>; HttpOnly; SameSite=Lax
Set-Cookie: PORTAL_SSO_REF=<sid>; Path=/; Max-Age=<剩余秒>; HttpOnly; SameSite=Lax
```

- 这两条写在本机门户的 **`POST /sys/login` 响应**里（不是 `/token`、不是 `/authorize` 响应）；第二条 `PORTAL_SSO_REF` 只是门户自己下次登录用来取回 `oldSid` 的引用，SSO 只认 `SSO_SID`。
- **没有 `Domain` 属性** → host-only Cookie，只属于浏览器地址栏访问的**主机名**；**端口不参与 Cookie 隔离**（`127.0.0.1:18085` / `19089` / `18086` 共享）。但 `localhost` 与 `127.0.0.1` 是两个不同主机名，互不共享。
- **`Path=/oauth2Server/oauth2`** → 只有请求路径以 `/oauth2Server/oauth2` 开头时浏览器才带它（`/authorize`、`/logout` 符合；客户端页面 `127.0.0.1:18085/...` 或门户其它路径不会带）。
- `HttpOnly`：页面 JS `document.cookie` 读不到；`SameSite=Lax`：允许**顶层 GET 导航**携带（跨站链接跳转、地址栏、302），但跨站 XHR/fetch 默认不带。
- 代码未写 `Secure`（HTTP 联调可工作）；生产 HTTPS 部署时应按安全基线在容器/网关层统一处理。

**何时被读取、被校验、被销毁**：

| 时机 | 行为 |
| --- | --- |
| 浏览器访问 `/authorize` | `SsoCookie.readSid(request)` → `sessionService.requireActive(sid)`：Redis 原子校验空闲超时/绝对过期/禁用门禁并刷新 `lastActiveAt`。有效且权限/绑定检查通过 → 直接签发 `code` 并 302 回回调（免密）；无效 → 保存 `pending` 并 302 到门户登录页 |
| 浏览器访问 `GET /logout` | 读到 `sid` → `sessionService.revoke(sid)` 销毁全局会话 → `tokenService.revokeByClientAndSub(clientId, sub)` 撤销该用户在该客户端的所有令牌族 → `SsoCookie.clear()` 下发 `SSO_SID=; Path=/oauth2Server/oauth2; Max-Age=0; HttpOnly; SameSite=Lax` → 302 回 `post_logout_redirect_uri` |
| 管理端/门户 | 禁用用户写 `sso:subject-disabled:<sub>` 并撤销该用户会话；`/internal/sso/revokeUserSessions` 可清退用户全部会话；管理查询用 `getActiveWithoutTouch()` 不续期，避免轮询把空闲会话一直续上 |
| 自然过期 | 空闲 30 分钟（每次有效校验会滑动续期）或自登录起 4 小时绝对过期 |

**为什么“一次登录、处处免密”**：`SSO_SID` 不属于任何单个客户端——登录门户一次，浏览器带着同一个 `SSO_SID` 访问任一已接入系统的 `/authorize`，SSO 都能认出“这个用户还在线”并直接签发 `code`。反过来：

- 全局退出清掉 `SSO_SID` + 全局会话 → 所有系统再访问 `/authorize` 都要重新登录；
- 仅撤销某客户端的令牌族不影响 `SSO_SID` → 该客户端可静默重新授权，其它系统完全不受影响；
- 客户端后端拿不到、也无法伪造 `SSO_SID`（它在浏览器里且 HttpOnly），所以“仅退本系统”后端就能做，“全局退出”必须由浏览器顶层访问 `GET /logout`。

### 4. `access_token` / `refresh_token` 与令牌族

- **签发**：客户端后端 `POST /token`（`grant_type=authorization_code` + `client_id/client_secret` + `code` + `redirect_uri`）。SSO 校验 code 未用/未过期、`client_id`/`redirect_uri` 匹配、全局会话仍活跃、用户状态与页面权限/绑定通过后，创建 Token family，返回 `access_token`、`refresh_token`、`token_type`、`expires_in`、`refresh_expires_in`、`openid`、`client_id`、`page_code`。
- **存储**：令牌原文只出现在这次响应里；Redis 只存 SHA-256 指纹与元数据（`sso:family-meta:<familyId>` 含 `familyId`、`sid`、`sub`、`clientId`、`authMode`、`pageCode`、过期时间等）。所以**从 Redis 或管理端接口都查不到令牌明文**，要拿令牌只能在 `/token` 响应里取。
- **校验**：客户端每次进入受保护页面/接口都调 `POST /checkAccessToken`（JSON）。SSO 依次校验：客户端凭据 → 指纹定位令牌 → 令牌所属全局会话 `requireActive(sid)` → 客户端启用且 `authMode`/`pageCode` 匹配 → 绑定关系（外部账号必绑时）→ `permissionService.canAccess(sub, client, page)`。全部通过返回 `active=true`、`uid`、`client_id`、`page_code`、`expires_in`；任一不通过返回 **HTTP 200 + `code=500`、`success=false`、`active=false`**。
- **刷新（轮换）**：`POST /token`（`grant_type=refresh_token`）。成功一次后旧 `refresh_token` 即作废（记入 `sso:refresh-token-used`），同时换发新的 access + refresh；**重放旧 refresh 会撤销整个令牌族**。新令牌寿命仍不超过所属全局会话。这正是客户端要“按会话串行刷新、成对替换”的原因。
- **撤销**：`POST /logout`（客户端凭据 + accessToken）→ `revokeByAccessToken` 撤销该令牌族（幂等，令牌已不存在返回 `revoked=false`）；全局退出会额外按 `clientId + sub` 撤销该用户在该客户端的全部令牌族；管理端还可按 `family_id`、按用户、按整端、按页面撤销。撤销后 `/checkAccessToken` 立刻返回 `code=500`。

### 5. 客户端本地会话与“本地令牌”

- 浏览器在客户端只拿一个会话 Cookie（示例名 `B_DEMO_SESSION`，`HttpOnly; SameSite=Lax`，HTTPS 下 `Secure`，默认 30 分钟超时），它只是 `HttpSession` 的句柄，**不是令牌**，SSO 也不认识它。
- 客户端 `HttpSession` 里保存：
  - `PageTokenStore` 中的 `StoredToken`：`accessToken`、`refreshToken`、`pageCode`、`subject`（即 `openid`）、`accessExpiresAt`、`refreshExpiresAt`。普通 SSO 全系统共用一个键 `__SSO_ONLY__`；页面受控按 `page_code` 每页各存一组。
  - `UserInfo`：登录回调时取一次（`id`、`userCode`、`name`、`companyCode`、`enableStatus`、`externalUserId`）。
  - 绑定模式下的 `localUserId`。
  - `LoginStateStore` 的事务：`state → { pageCode, targetPath, startedAt, expiresAt }`（10 分钟过期、最多 16 条）。
- 两种会话**互不替代**：
  - 本地会话没了（超时/退出/换浏览器）而 `SSO_SID` 还在 → 重新进页面时 B 会重新发起授权，SSO 免密发 `code`，用户无感回到页面；
  - `SSO_SID` 没了（过期/全局退出）而本地会话还在 → 本地令牌因 `/checkAccessToken` 依赖全局会话而变成 `code=500`，刷新也会失败，B 清本地令牌并跳登录页。

### 6. 几个容易误认的东西

| 东西 | 真实身份 |
| --- | --- |
| `client_secret` | **客户端系统的密钥**（证明“我是 B 系统”），不是用户凭证；只留在客户端后端 |
| 门户 `x-access-token`（`eyJ...` JWT） | 门户 JeecgBoot 管理端自己的登录 JWT，与 SSO 协议接口无关，调 SSO 时无需携带 |
| `state` | 客户端生成的登录事务号（防伪造/重放、记忆回跳目标），不是令牌、也不是 SSO 发的 |
| `code` | 一次性授权码，60 秒、单次有效；不是 access_token，也不能直接访问资源 |
| `B_DEMO_SESSION` | 客户端会话句柄；浏览器还带 `SSO_SID`。两者由不同服务写入与校验、互不读取（客户端独立域名时属于不同主机名；同一主机不同端口时共用主机名但同样互不读取） |

---

## 二、一次完整流程：凭证怎么流转

下面按普通单点登录 `SSO_ONLY`（不传 `page_code`）说明；页面受控仅多传 `page_code` 并按其做绑定校验。默认值来自 `SsoProperties` 与客户端 `application.yml`。

### 阶段 1 进入受保护页面，客户端没有本地令牌

1. 浏览器访问受保护页面（如 `GET /pages/orders`）；客户端守卫 `PageAccessService.enter()` 读取 `HttpSession` 中的 `StoredToken`，没有。
2. 客户端生成 `state`（16–512 位随机串），把 `{ state → 回跳目标 /pages/orders }` 记入 `LoginStateStore`（10 分钟）。
3. 客户端返回 **302** 到 `GET {SSO}/authorize?response_type=code&client_id=...&redirect_uri=...&state=...`（普通模式不传 `page_code`）。

### 阶段 2 SSO 校验客户端与全局会话

4. SSO `/authorize` 校验：`client_id` 已启用、`redirect_uri` 等于登记的 `sysAddress + callbackAddress`（逐字相等，否则 400 `invalid_client`，不跳转）、`response_type=code`、`state` 合法（否则回跳带 `error=invalid_request`）。
5. 读取浏览器带来的 `SSO_SID`：
   - **有效**（`requireActive` 通过）→ 校验用户状态与页面权限/绑定 → `codeService.issue(sid, sub, pending)` 签发一次性 `code` → **302 回 `redirect_uri?code=...&state=...`**（免密，不需要门户登录页）。
   - **无效/不存在** → 保存 `pending`（客户端、回调、state、页面等，10 分钟）→ **302 到 `portalLoginUrl?_sso=<pendingId>`**（同一 `client_id+state` 无会话重试超 3 次则回跳 `error=too_many_attempts`）。

### 阶段 3 门户登录，建立 `SSO_SID` 并直接拿到回跳地址

6. 用户在门户登录页输入账号密码（门户原有的验证码、Shiro 登录流程不变），提交 `POST /sys/login`（携带门户表单里的 `_sso=<pendingId>`）。
7. 门户登录成功后，`LoginController.attachSsoSession()` 调用回环接口 `POST /internal/sso/beginSession`（仅本机回环 + `X-INNER-TOKEN`）：若 `oldSid` 存在且同用户则先撤销旧会话 → **创建新的全局会话**（写 `sso:session:<sid>`、`user-sessions` 索引）→ 消费 `pending` → 校验 client/redirect_uri/authMode/页面权限 → **直接签发 `code`**，用 `RedirectBuilder` 生成**客户端回调地址**作为 `redirectUrl` 返回；若用户无权限则生成带 `error=access_denied` 的回跳地址。
8. 门户在 `/sys/login` 响应中写入 `SSO_SID`（以及门户自用的 `PORTAL_SSO_REF`），并把 `redirectUrl` 以 `ssoRedirect` 返回给门户前端；门户前端执行 `window.location.href = ssoRedirect`，浏览器**直接跳到客户端固定回调** `...?code=...&state=...`（不再绕回 SSO `/authorize`）。

> 换言之：有 `SSO_SID` 的路径是 `/authorize → 302 回调`；首次登录的路径是 `/authorize → pending → 门户登录 → beginSession（建会话 + 发 code）→ 重复跳转到回调`。

### 阶段 4 固定回调：把 `code` 换成客户端自己的会话

9. 浏览器访问 `GET /api/auth/callback?code=...&state=...`（后端直接处理，不能被前端路由拦截）。
10. 客户端依次执行（顺序固定）：
    1. **先消费 `state`**：`states.consume(session, state)` 取出并删除登录事务（不存在/过期/已用 → 400）。
    2. 校验无 `error`、有 `code` 且非空（`access_denied` → 403，不自动重试）。
    3. 后端调 `POST {SSO}/token`（表单：`grant_type=authorization_code`、`client_id`、`client_secret`、`code`、`redirect_uri`）→ 得到 `access_token`、`refresh_token`、`openid`、`client_id`、`page_code`、`expires_in`。
    4. 核对签发结果：令牌和 `openid` 非空、`client_id` 是本系统、`page_code` 与模式相符。
    5. 再调 `POST {SSO}/checkAccessToken`（JSON：`clientId`、`clientSecret`、`accessToken`；受控加 `pageCode`），要求 `success && code==200 && active==true && client_id/page_code/uid` 全部匹配；这一步不通过说明全局会话已失效或权限被收回 → 403。
    6. 调 `POST {SSO}/getUserInfoByOauth2`（表单：`client_id`、`client_secret`、`tokenValue`）取 `UserInfo`；要求 `user.id == openid` 且 `enableStatus == 1`；绑定模式还要求 `externalUserId` 对应本地账号存在且启用。
    7. 写会话：若同一会话换了用户/本地账号先清旧令牌；`request.changeSessionId()`（防会话固定）；**先写 `UserInfo` / `localUserId`，再写 `StoredToken`**（避免无锁快路径读到新令牌配旧用户）。
    8. 返回 **303** 到阶段 1 记下的回跳目标（如 `/pages/orders`），相对路径按当前回调的源解析。

### 阶段 5 后续访问与令牌刷新

11. 浏览器每次访问受保护页面/接口都带客户端会话 Cookie（示例 `B_DEMO_SESSION`）；客户端从会话取 `StoredToken`。
12. 客户端实时调 `POST /checkAccessToken` 校验当前 `access_token`：通过且 `active/client_id/page_code/uid` 匹配 → 放行（绑定模式先复核本地账号）。
13. 校验失败 → 用 `refresh_token` 调 `POST /token` 刷新（**同一会话串行、单飞**，避免一次性 refresh 被并发消费）：成功后对新令牌再 `checkAccessToken`，通过则成对替换本地令牌；失败（`code=400`、绑定异常、通信异常）清掉本地令牌并回到阶段 1 重新授权——此时若 `SSO_SID` 仍有效则直接免密回跳。
14. 平台不可达或 5xx：当前请求返回 502/503，**失败关闭**，不放行也不自动循环跳转。

### 阶段 6 三种退出与撤销

| 动作 | 调用方 | 凭据 | 对全局会话 `SSO_SID` | 客户端令牌族 | 浏览器需要什么 |
| --- | --- | --- | --- | --- | --- |
| 客户端本地退出（示例 `POST /api/auth/logout/system`） | 客户端前端 → 客户端后端 | 客户端会话 | 不动 | 由客户端后端再调下面的 `POST /logout` 撤销 | 普通请求即可（XHR） |
| **仅退本系统**：`POST {SSO}/logout`（JSON：`clientId`、`clientSecret`、`accessToken`） | 客户端后端 | `client_id` + `client_secret` + `accessToken` | **不动** | 撤销该 `accessToken` 所属令牌族（`revokeByAccessToken`）；响应 `{ "revoked": true }` | 不需要 `SSO_SID`；幂等，令牌已失效返回 `revoked=false` |
| **全局单点退出**：`GET {SSO}/logout?client_id=...&post_logout_redirect_uri=...` | **浏览器顶层导航**（前端 `location.href`、`<a href>`、`<form>` 或后端 302 均可） | 浏览器自动携带 `SSO_SID`；`post_logout_redirect_uri` 必须与 `sys_address` 同源 | **销毁全局会话并清除 `SSO_SID`** | 撤销该用户在该客户端的全部令牌族（`revokeByClientAndSub`） | 必须浏览器顶层访问（`SameSite=Lax` + 清 Cookie + 302 回跳）；`router.push`、跨站 XHR 不行 |
| 管理端强退：`POST /common/sysSso/revokeClientUserTokens` / `revokeClientTokens` / `revokeFamily` / `revokeClientPageTokens` | 管理端 | 管理员登录态 + 权限 | **不动** | 按用户/整端/单 family/页面撤销 | 不涉及浏览器 |

**退出后的判读**：

- `POST /logout` 后再查 `GET /common/sysSso/clientUserStatus?clientId=...`（`userId` 传平台用户 ID 即 `sub`，不是用户名；也可省略查全部）→ `active_count` 变 0，说明令牌族已撤；但浏览器访问 `/authorize` 仍可免密，因为 `SSO_SID` 还在。
- `GET /logout` 成功时 SSO 日志为 `[SSO-ClientLogout] 客户端发起全局单点登出完成: clientId=..., sub=<平台用户id>, revokedClientFamilies>=1, redirectTo=...`；若日志为 `sub=null, revokedClientFamilies=0`，说明这次请求没带 `SSO_SID`（例如普通 curl 未用 Cookie Jar），只下发了清 Cookie 指令，**并未撤销全局会话**。
- 真正的全局退出判据：浏览器再次访问业务页面/`/authorize` 会跳门户登录页要求重新输入密码；DevTools 中 `SSO_SID` 消失。

### 阶段 7 常见误解速查

1. “`SSO_SID` 只在浏览器里，SSO 凭它认出用户” ✅；但它本身不含用户信息，用户数据在 SSO Redis 的会话里。
2. “`B_DEMO_SESSION` 是令牌 / 能拿去调 SSO” ❌：它只是客户端会话句柄，SSO 不认。
3. “`/token` 会下发 `SSO_SID`” ❌：`SSO_SID` 只在门户登录响应里写；`/token` 只返回用户令牌。
4. “浏览器能看到 access_token” ❌：令牌明文只在客户端后端；浏览器只有 `B_DEMO_SESSION`，Redis 里也只有 SHA-256 指纹。
5. “仅退本系统后 `clientUserStatus` 还是 1” ❌：`POST /logout` 撤销令牌族后应为 0；“仅”指不动门户登录态。
6. “Apifox/curl 调 `GET /logout` 返回 302 就代表用户被全局退出了” ❌：没带 `SSO_SID` 时什么都没撤，需浏览器带 Cookie 或在同一浏览器验证。

---

## 三、管控边界：为什么每次请求都要调 `/checkAccessToken`

**SSO 服务端无法强制客户端“每个请求都来校验”**——`/checkAccessToken` 是客户端后端主动调用的查询接口，平台不能向客户端的本地会话“推送”撤销，也清不掉客户端自己的会话 Cookie（示例 `B_DEMO_SESSION`）。是否每次校验，取决于客户端是否按接入规范实现。

### 1. 按规范做：每次受保护请求实时校验（本指南与示例的实现）

- 进入受保护页面/接口 → 取出本地 `StoredToken` → 调 `/checkAccessToken` → 通过才放行（绑定模式先复核本地账号）；
- `active=false` / `code=500` → 先调刷新一次 → 仍失败则清本地令牌 → 重新走授权（`SSO_SID` 还在时免密，否则重新登录）；
- 效果：管理员强退（`revokeFamily`、`revokeClientUserTokens`）、停用用户、页面权限收回、全局退出、解绑/换绑，**下一次请求立刻生效**；令牌自然过期后也必须回 SSO 刷新或重新授权；
- 代价：SSO 成为每个请求路径上的同步依赖。SSO 不可达或返回 5xx 时应 **502/503 失败关闭**，不能降级为“用上次结果继续放行”。

### 2. 不校验会怎样（失控场景）

如果客户端只在登录时用 `code` 换一次令牌，之后**再也不调 `/checkAccessToken`、也不处理刷新失败**，而本地会话（`HttpSession` 或自签 Cookie）又设得很长甚至在服务端永久保存：

- 首次登录之后就不再回 SSO，事实上退化成“只在第一次借用 SSO 登录”的独立系统；
- 管理员在平台撤销令牌/停用用户/全局退出时，SSO 侧立刻把令牌和全局会话标记为失效，但客户端不主动来问，就会**继续用自己的本地会话放行**——平台无法远程把已进入的用户踢出去；
- 因此接入验收要检查这一点：**不调用校验的改造不算接入成功**。

平台能强制的“兜底”只有令牌/会话寿命（它只决定“客户端下次来问或刷新时必然失败”，替代不了每次校验）：

| 边界 | 默认值（`SsoProperties`） | 作用 |
| --- | --- | --- |
| `access_token` 有效 `expires_in` | 2 小时 | 超时后刷新/校验失败 |
| `refresh_token` | 30 天，且不超过全局会话 | 刷新必须回 SSO；一次轮换，重放撤族 |
| 全局会话空闲 / 绝对超时 | 30 分钟 / 4 小时 | 过期后 `requireActive` 不通过，校验/刷新均失败 |
| 用户禁用门禁 | `sso:subject-disabled:<sub>` | 即使有旧令牌，校验/刷新也失败 |
| 全局退出 / 管理端撤销 | 立即 | 令牌族、全局会话立即失效（客户端下次询问时生效） |

> 关键：客户端如果“既不校验、也不刷新”，它自己的本地会话并不会自动失效。所以令牌寿命只是兜底，**实时管控靠的是客户端每次校验 + 失败后回 SSO**。

### 3. 觉得改造重：可以落地的折中方式（仍然有管控）

1. **校验收口到一处**：在拦截器/Filter/中间件里统一调 `checkAccessToken`（示例只写在 `PageAccessService.enter()` 一个入口），不要每个 Controller 重复写；所有受保护页面和数据接口走同一个守卫。
2. **分接口分级**：页面入口 + 写操作（提交、导出、改权限、删除）实时校验；纯展示读接口可以缓存 **5–30 秒**的正向校验结果——缓存键必须包含 `accessToken`，只缓存 `active=true` 且绑定字段全部匹配的结果，**不缓存通信异常**，退出/换用户/刷新时清除对应缓存。撤销延迟最多等于缓存 TTL，需业务确认能接受。
3. **网关统一校验**：用 Nginx `auth_request` 或 API 网关插件在入口统一调校验，业务代码零改动。
4. **缩短令牌/会话寿命**：安全要求高时可把 `access-token-ttl`、`session-idle-timeout`、`session-absolute-timeout` 调短（在 `SsoProperties` / 配置里），但客户端仍要在下次校验时执行拒绝，且体验会变差（更频繁回 SSO）。
5. **不要**把“不校验”当作性能优化：管理端强制撤销、全局退出、停用账号都会失效，这类风险必须提前和客户/安全评审确认。

### 4. 验收时怎么发现“假接入”

- 登录后，管理端调用 `POST /common/sysSso/revokeClientUserTokens`（`{"clientId":"demo_client_b","userId":"<平台用户ID>"}`），再让该用户点一个业务页面/发一个接口请求：**下一次请求就应被拒绝**（重新授权或回登录页），而不是仍能正常返回数据；
- 停掉 SSO 服务后再访问受保护页面：客户端应返回 502/503 或报错，而不是继续放行；
- 查客户端代码/日志，确认每个受保护入口都会调 `/checkAccessToken`（或命中其短缓存且在 TTL 内），而不是只在回调里调一次。

