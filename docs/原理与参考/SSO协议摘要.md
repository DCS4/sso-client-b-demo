# SSO 协议摘要

本文是平台认证服务（`sac-module-sso`）对外提供的接口参考，按接口列出请求格式、字段、响应、判定规则和错误。完整契约以平台管理员提供的《SSO 接口文档》为准；要理解凭证之间的关系先读 [SSO 原理与凭证模型](SSO原理与凭证模型.md)；要逐个接口用工具调用见 [SSO 接口 API 工具测试清单](SSO接口API工具测试清单.md)。

> 示例地址统一使用现场联调地址：平台认证前缀 `http://192.9.230.21:19089/oauth2Server/oauth2`，客户端 `http://192.9.230.21:18085`，固定回调 `http://192.9.230.21:18085/api/auth/callback`。本机自测把 `192.9.230.21` 换成 `127.0.0.1`。接口路径后的示例值均为演示，实际替换为平台分配的客户端编号/密钥、登记回调和自己的 `state`。

## 0. 公共约定

| 项 | 说明 |
| --- | --- |
| 接口前缀 | `http://<平台>/oauth2Server/oauth2`（不是门户登录网页，也不是 `/internal/sso`） |
| 调用方 | **只有 `GET /authorize` 和 `GET /logout` 由浏览器顶层导航访问**；其余 5 个接口必须由客户端后端调用，禁止浏览器或前端直调（会泄露 `client_secret` 和令牌） |
| 请求格式 | `/token`、`/getUserInfoByOauth2`：`application/x-www-form-urlencoded`；`/checkAccessToken`、`POST /logout`：`application/json`；两个 GET：浏览器 Query |
| 字段命名 | 表单接口用下划线（`client_id`、`client_secret`、`grant_type`、`tokenValue`）；JSON 请求用驼峰（`clientId`、`clientSecret`、`accessToken`、`pageCode`）；**响应里为下划线**（`access_token`、`refresh_token`、`expires_in`、`client_id`、`page_code`，用户信息里的 `externalUserId` 除外） |
| 统一响应外壳 | 除 `GET /authorize` 的 400 错误和 `GET /logout` 的错误外，响应形如 `{ "success": true, "message": "", "code": 200, "result": {}, "timestamp": 1798544070183 }` |
| 成功判定 | **同时满足 `success == true` 且 `code == 200`**；HTTP 200 不代表业务成功（例如 `/checkAccessToken` 令牌无效时是 HTTP 200 + `code=500`） |
| 常见业务码 | `200` 成功；`400` 参数或一次性凭证错误；`401` 客户端认证失败；`500` 令牌无效或无权限（HTTP 仍为 200） |
| 调用方约束 | 客户端凭据 `client_id`/`client_secret` 只放后端；日志不记 `client_secret`、`code`、令牌、Cookie、完整回调查询串 |
| 超时与故障 | 后端调用平台设短超时（示例连接 2s、读取 3s）；平台 5xx 或网络异常按失败关闭，返回 502/503，不放行、不循环重跳 |

**三种接入模式的接口差异**：

| 接口 | 普通单点登录 `SSO_ONLY` | 页面受控 `PAGE_CONTROLLED` | `SSO_ONLY` + 外部账号绑定 |
| --- | --- | --- | --- |
| `GET /authorize` | 不传 `page_code` | **必传 `page_code`** | 不传 `page_code`；未绑定用户回跳 `error=access_denied` |
| `/token`（兑换/刷新） | `page_code` 为空 | `page_code` 等于当前页；刷新后仍绑定同一页 | `page_code` 为空 |
| `/checkAccessToken` | 不传 `pageCode`，响应 `page_code` 为空 | **必传 `pageCode`**，响应 `page_code` 必须等于当前页 | 不传 `pageCode` |
| `/getUserInfoByOauth2` | 无 `externalUserId` | 无 `externalUserId` | **多返回 `externalUserId`**（本地账号编号） |
| `POST /logout` | 撤销本系统令牌族 | 撤销对应页面令牌族 | 撤销本系统令牌族 |

## 1. `GET /authorize` — 发起授权（浏览器）

```http
GET /oauth2Server/oauth2/authorize?response_type=code
  &client_id=client_xxx
  &redirect_uri=http%3A%2F%2F192.9.230.21%3A18085%2Fapi%2Fauth%2Fcallback
  &state=3f9c2a7b8d1e4f60a5b2c9d7e1f04a6b
  [&page_code=B_PAGE_01]
```

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `response_type` | 是 | 固定 `code` |
| `client_id` | 是 | 平台登记的客户端编号 |
| `redirect_uri` | 是 | 平台登记的固定回调（`sysAddress + callbackAddress`），必须逐字一致；拼 URL 时 URL 编码一次 |
| `state` | 是 | 客户端后端生成的一次性随机串，长度 **16–512** 位，与当前会话绑定；回调时原样返回 |
| `page_code` | 视模式 | 仅 `PAGE_CONTROLLED` 必传；`SSO_ONLY` 不能传。值必须来自后端页面目录，不能信任浏览器传入 |

**响应：HTTP 302，无响应体，看 `Location`**

| 场景 | HTTP | `Location` / 响应 | 说明 |
| --- | --- | --- | --- |
| 已有有效 `SSO_SID`，且用户状态/权限/绑定通过 | 302 | `<redirect_uri>?code=<一次性code>&state=<原state>` | 免密直接回客户端回调 |
| 无 `SSO_SID` 或全局会话失效 | 302 | `<portalLoginUrl>?_sso=<pendingId>` | 登录后门户引导浏览器回客户端回调 |
| 用户已登录但无客户端/页面权限、账号停用或绑定不通过 | 302 | `<redirect_uri>?error=access_denied&state=<state>` | 客户端提示无权限，不自动重试 |
| `response_type` 非 `code`，或 `state` 缺失/长度不符 | 302 | `<redirect_uri>?error=invalid_request&state=<state或空>` | 检查请求参数 |
| `PAGE_CONTROLLED` 下未传或传了未启用的 `page_code` | 302 | `<redirect_uri>?error=invalid_page&state=<state>` | 检查页面登记 |
| 同一 `client_id + state` 无会话重试超过 3 次 | 302 | `<redirect_uri>?error=too_many_attempts&state=<state>` | 每次发起换新 `state` |
| `client_id` 未登记/停用，或 `redirect_uri` 与登记不一致 | **400** | `{"error":"invalid_client","error_description":"客户端未登记或固定回调地址不匹配"}` | 不向未登记地址跳转 |

**要点**：
- `code` 默认 60 秒有效、只能兑换一次。
- `state` 由客户端保存并一次性消费；服务端只校验长度并原样回传。
- 不要手输 `/authorize?...&state=...` 做完整流程：客户端会话里没有对应的登录事务，回调会报“登录事务不存在”。应从客户端受保护页面进入。
- URL 中绝不能出现 `client_secret`。

## 2. `POST /token` — 授权码兑换（后端）

`Content-Type: application/x-www-form-urlencoded`

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `grant_type` | 是 | `authorization_code` |
| `client_id` | 是 | 客户端编号 |
| `client_secret` | 是 | 客户端密钥 |
| `code` | 是 | `/authorize` 返回的一次性授权码 |
| `redirect_uri` | 是 | 与授权请求、平台登记完全一致 |

```http
POST /oauth2Server/oauth2/token
Content-Type: application/x-www-form-urlencoded

grant_type=authorization_code&client_id=client_xxx&client_secret=...
&code=ONE_TIME_CODE&redirect_uri=http://192.9.230.21:18085/api/auth/callback
```

响应 `result` 字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `access_token` | string | 访问令牌，用于校验、取用户信息和注销 |
| `refresh_token` | string | 刷新令牌，一次轮换；重放会撤销整个令牌族 |
| `token_type` | string | `Bearer` |
| `expires_in` | integer | access_token 有效期（秒），不超过所属全局会话寿命 |
| `refresh_expires_in` | integer | refresh_token 有效期（秒），不超过所属全局会话寿命 |
| `client_id` | string | 必须等于本系统客户端编号 |
| `scope` | string | 页面受控形如 `page:B_PAGE_01`；普通模式为系统级范围 |
| `openid` | string | 平台用户编号（即 `sub`），必须与用户信息 `id` 一致 |
| `page_code` | string/null | 普通单点登录为 `null`；页面受控必须等于本次页面编码 |

示例：

```json
{
  "success": true,
  "code": 200,
  "message": "",
  "result": {
    "access_token": "...",
    "refresh_token": "...",
    "token_type": "Bearer",
    "expires_in": 7200,
    "refresh_expires_in": 14400,
    "client_id": "client_xxx",
    "scope": "page:B_PAGE_01",
    "openid": "9001",
    "page_code": "B_PAGE_01"
  }
}
```

**失败**：`code` 过期/已使用、`redirect_uri` 不一致或刷新令牌被重放 → HTTP/业务 `400`（常见 `invalid_grant`）；客户端编号或密钥错误 → HTTP 401 外壳 `code=401`“客户端认证失败”。客户端拿到令牌后必须核对 `client_id`、`page_code`、`openid` 和令牌非空。

## 3. `POST /token` — 刷新令牌（后端）

仍调用 `/token`，`grant_type=refresh_token`：

```http
POST /oauth2Server/oauth2/token
Content-Type: application/x-www-form-urlencoded

grant_type=refresh_token&client_id=client_xxx&client_secret=...&refresh_token=...
```

- 响应结构与授权码兑换相同；**access_token 和 refresh_token 都会变化**。
- 旧 `refresh_token` 立即失效，**重放旧值会撤销整个令牌族**，连刚换出的新令牌也可能失效。客户端必须按会话（页面受控按页面）串行刷新、拿到锁后重读令牌，避免并发重放。
- 刷新返回业务失败（如 `400`）或通信异常时，客户端清除本地对应令牌并重新授权；新令牌绑定异常同样清除，不保留结果不确定的旧刷新令牌。

## 4. `POST /checkAccessToken` — 实时校验（后端）

`Content-Type: application/json`

```json
{
  "clientId": "client_xxx",
  "clientSecret": "...",
  "accessToken": "...",
  "pageCode": "B_PAGE_01"
}
```

`pageCode` 仅页面受控必传；普通单点登录省略。响应 `result`：

```json
{
  "active": true,
  "uid": "9001",
  "client_id": "client_xxx",
  "page_code": "B_PAGE_01",
  "expires_in": 7000
}
```

**判定有效必须同时满足**：外壳 `success == true && code == 200`；`active == true`；`client_id` 等于本系统；`page_code` 与本次请求一致（普通模式必须为空）；`uid` 等于本地令牌持有人 `openid`。页面受控还需返回页面编码等于当前页。

**无效令牌**通常是 HTTP 200 + `code=500`、`success=false`、`result.active=false`（或空 result），不区分不存在、过期、撤销或权限不足；客户端应按“先尝试刷新一次 → 仍失败则清本地令牌并重新授权”处理。客户端凭据错误返回 HTTP 401“客户端认证失败”。平台不可达/5xx 必须失败关闭，不能按“令牌无效”放行。

## 5. `POST /getUserInfoByOauth2` — 获取用户资料（后端）

`Content-Type: application/x-www-form-urlencoded`

```http
POST /oauth2Server/oauth2/getUserInfoByOauth2
Content-Type: application/x-www-form-urlencoded

client_id=client_xxx&client_secret=...&tokenValue=...
```

> 字段名是 `tokenValue`（不是 `access_token`）；URL 不要带 `/authorize` 的 query 参数（其中 `client_id` 会与表单重名导致认证失败）。

`result` 字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | string | 平台用户编号，必须等于令牌的 `openid` |
| `userCode` | string | 用户编码 |
| `name` | string | 姓名 |
| `companyCode` | string | 单位编码 |
| `enableStatus` | integer | `1` 为启用；其他值客户端应拒绝建立会话 |
| `externalUserId` | string | **仅平台维护外部账号绑定模式返回**：客户端本地账号编号；缺失或未启用时客户端应拒绝 |

**校验要求**：`user.id == openid` 且 `enableStatus == 1`；绑定模式还要求 `externalUserId` 非空且对应本地账号存在并启用。令牌无效或用户停用返回 HTTP 401“令牌无效或用户已停用”。

## 6. `POST /logout` — 撤销本客户端令牌（后端，仅退出本系统）

`Content-Type: application/json`

```json
{
  "clientId": "client_xxx",
  "clientSecret": "...",
  "accessToken": "..."
}
```

响应 `result`：`{ "revoked": true }`。

- 撤销该 `access_token` 所属令牌族（页面受控按页撤销）；**不清除平台 `SSO_SID`**，不动其他客户端，也不动门户登录态。
- 幂等：令牌已失效或已撤销返回 `revoked=false`，不报错。
- 撤销后 `/checkAccessToken` 立刻失效；但由于 `SSO_SID` 仍在，浏览器再次访问 `/authorize` 可以免密取得新授权——这是预期行为。

## 7. `GET /logout` — 全局单点退出（浏览器顶层导航）

```http
GET /oauth2Server/oauth2/logout?client_id=client_xxx
  &post_logout_redirect_uri=http%3A%2F%2F192.9.230.21%3A18085%2F
```

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `client_id` | 是 | 已启用客户端编号 |
| `post_logout_redirect_uri` | 是 | 退出后回跳地址；必须与平台登记的 `sysAddress` **协议、主机、端口严格同源**，否则 400 |

行为：
1. SSO 读取浏览器自动携带的 `SSO_SID`；有效则销毁 Redis 中的全局会话，并撤销该用户在该客户端下的全部令牌族。
2. 下发清除 `SSO_SID` 的 `Set-Cookie`，302 回 `post_logout_redirect_uri`。
3. 之后访问任一已接入系统的 `/authorize` 都需要重新登录门户。

**必须由浏览器顶层导航**（`window.location.href`、`<a href>`、`<form>`、后端 302），不能用 `router.push` 或跨站 XHR/fetch：`SSO_SID` 是 `SameSite=Lax`，只有顶层导航才会携带并处理清 Cookie 与 302。若请求没带 `SSO_SID`（如普通 curl/Apifox 未保存 Cookie），服务端只返回清 Cookie 指令与 302，**不会真正退出全局会话**。

## 8. 错误处理原则

| 情况 | 典型响应 | 客户端处理 |
| --- | --- | --- |
| `/authorize` 的 `client_id` 或 `redirect_uri` 与登记不符 | HTTP 400 JSON `invalid_client` | 核对登记地址与配置，不重试跳转 |
| 授权回跳带 `error=access_denied` | 302 回回调带错误参数 | 提示无权限（或绑定未开通），不循环重跳 |
| 授权回跳 `invalid_request` / `invalid_page` / `too_many_attempts` | 302 回回调带错误参数 | 修正参数/换新 `state`/核对页面登记；`invalid_page` 查页面编码 |
| `/token` 或 `/getUserInfoByOauth2` 返回 401“客户端认证失败” | HTTP 401 | 查 `client_id`/`client_secret`、Content-Type、URL 是否混入 query 重复字段 |
| `/token` 返回 400 `invalid_grant` | HTTP/业务 400 | `code` 过期/重复/重放；清本地令牌重新授权 |
| `/checkAccessToken` 返回 `code=500` 或 `active=false` | HTTP 200 | 刷新一次；仍失败则清本地令牌并重新授权 |
| 用户信息 `enableStatus != 1` 或 `id != openid` | 业务失败/401 | 拒绝建立会话或清理本地身份 |
| 平台 5xx、超时、连接失败 | HTTP 5xx/异常 | 当前请求返回 502/503，不放行、不降级；保留还是清除本地令牌见对应指南的超时表 |
| 全局退出 400 | HTTP 400 | 核对 `client_id` 与 `post_logout_redirect_uri` 是否与 `sysAddress` 同源 |
