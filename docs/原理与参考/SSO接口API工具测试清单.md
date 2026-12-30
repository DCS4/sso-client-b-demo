# SSO 接口 API 工具测试清单（按平台实际登记值，Apifox / Postman / curl 可直接用）

协议字段与判定规则见 [SSO 协议摘要](SSO协议摘要.md)。给接入方和调试人员用的“照着填就能发请求”的接口清单。所有地址、参数名、请求格式均对齐平台登记的客户端记录与客户端 `backend/src/main/java/com/dcs4/ssoclient/sso/SsoClient.java`、服务端 `sac-module-sso` 的实际实现。

> **先看清 API 工具能测到哪一步**：SSO 是浏览器授权码流程，`GET /authorize` 和 `GET /logout` **必须由浏览器整页导航**（要写/清 `SSO_SID` Cookie、显示门户登录页），API 工具只能看到 302 响应头，无法代替人登录。推荐做法：**用浏览器打开 `/authorize` 完成登录、从回调 URL 拿到 `code`，再把这个 `code` 填进 Apifox 测其余 5 个后端接口**。

---

## 0. 本次 Apifox 模拟所依据的平台登记信息

平台查询 `sys_sso` 得到该客户端的实际登记值（以下字段决定所有请求怎么填）：

| 登记字段 | 实际值 | 对测试的影响 |
| --- | --- | --- |
| `clientId` | `demo_client_b` | 所有接口的 `client_id` / `clientId` 都填它 |
| `sysAddress` | `http://192.9.230.21:18085` | 客户端对外系统地址；全局退出回跳必须与它**协议、主机、端口严格一致** |
| `callbackAddress` | `/api/auth/callback` | 与 `sysAddress` 拼接后得到完整固定回调：`http://192.9.230.21:18085/api/auth/callback`，所有涉及 `redirect_uri` 的地方逐字一致 |
| `authMode` | `1`（`SSO_ONLY`，普通单点登录） | **不传 `page_code` / `pageCode`**；校验结果 `page_code` 应为空；服务端不按页面权限拦截 |
| `externalAccountRequired` | `false` | 平台未开外部账号必绑；`/getUserInfoByOauth2` **不使用 `externalUserId`**，回调也不会因未绑定而 `access_denied` |
| `status` | `1`（启用） | 客户端可用 |
| `secretVersion` | `1` | 密钥版本；明文 `client_secret` 从仓库根目录 `.env` 的 `SSO_CLIENT_SECRET` 复制，本文不写明文 |

> **一个需要留意的口径差异**：本仓库 `.env` 当前把 `SSO_REQUIRE_EXTERNAL_ACCOUNT=true`，而平台登记是 `externalAccountRequired=false`。Apifox 直接模拟平台协议时按 **平台登记（必绑关闭）** 执行即可；如果要用 `sso-client-demo` 真机联调，请把 `.env` 的 `SSO_REQUIRE_EXTERNAL_ACCOUNT` 改为 `false` 与平台一致（否则回调拿不到 `externalUserId` 会被客户端拒绝）。

### 本机跑 demo 的两种方式别混用（否则会反复跳登录页或回调 400）

| 方式 | 浏览器打开 | 平台登记的 `sysAddress` | `.env` 的 `B_CALLBACK_URL` | 说明 |
| --- | --- | --- | --- | --- |
| **单 JAR（推荐联调）** | `http://127.0.0.1:18085` | `http://127.0.0.1:18085` | `http://127.0.0.1:18085/api/auth/callback` | 首页、页面、回调同源，与当前登记一致 |
| **Vite 双进程开发** | `http://127.0.0.1:5173` | `http://127.0.0.1:5173` | `http://127.0.0.1:5173/api/auth/callback` | 需把平台登记也改成 5173；Vite 设 `server.host: '127.0.0.1'`，代理 `/api`、`/pages` 到 `http://127.0.0.1:18085`，重启 B 后端使 `.env` 生效 |

三条规矩：

1. **主机名分两组统一**：**平台侧**——门户登录页（`sso.portal-login-url` / `SSO_PORTAL_BASE_URL`）与 SSO 授权入口必须同一个主机名；**客户端侧**——浏览器地址栏、平台登记 `sysAddress`、`B_CALLBACK_URL` 必须同一个主机名。`localhost` 与 `127.0.0.1` 是两个不同主机名，Cookie 不共享。常见症状：登录完又跳登录页（`SSO_SID` 写到另一个主机名了，查平台侧）、回调报“登录事务不存在、过期或已使用”（`B_DEMO_SESSION` 写到另一个主机名了，查客户端侧）。
2. **`B_CALLBACK_URL` 必须等于 `sysAddress + callbackAddress`**（登记回调路径是 `/api/auth/callback`）。
3. **不要手输 `/authorize?...&state=...` 做完整验证**：`state` 必须由 B 后端在浏览器访问 `/pages/orders` 等受保护页面时生成并写入 `B_DEMO_SESSION`；手输的 `state` 在 B 会话里不存在，回调必报 400。首页 `/` 不设守卫，显示“尚未取得页面授权”属正常，点【订单查询】才会触发授权跳转。

### Apifox 环境变量速填表

在 Apifox 中建一个环境，按下面填好固定值；其余四个运行时变量从浏览器/响应里回填：

| 变量名 | 值 | 说明 |
| --- | --- | --- |
| `{{baseUrl}}` | `https://192.9.230.21:19089/oauth2Server/oauth2` | 平台认证接口前缀（`SSO_BASE_URL`），不是门户登录页 |
| `{{client_id}}` | `demo_client_b` | 对应登记 `clientId` |
| `{{client_secret}}` | 从 `.env` 的 `SSO_CLIENT_SECRET` 复制 | 仅本机环境变量，勿写入共享文档/截图 |
| `{{callback_url}}` | `http://192.9.230.21:18085/api/auth/callback` | `sysAddress + callbackAddress`，**逐字一致** |
| `{{post_logout_redirect_uri}}` | `http://192.9.230.21:18085/` | 与 `sysAddress` 同源 |
| `{{state}}` | 例如 `ApifoxState202612290001` | 16–512 位随机串，**每次测试换新的** |
| `{{code}}` | 浏览器回调 URL 中的 `code` | 60 秒内有效、一次性 |
| `{{access_token}}` | `/token` 返回的 `result.access_token` | 后续 3 个接口用 |
| `{{refresh_token}}` | `/token` 返回的 `result.refresh_token` | 仅刷新一次，勿重放 |

统一响应外壳：

```json
{ "success": true, "message": "", "code": 200, "result": {} }
```

判定成功必须**同时**满足 `success == true` 且 `code == 200`。字段命名：表单接口用下划线（`client_id`、`client_secret`、`grant_type`），JSON 接口用驼峰（`clientId`、`clientSecret`、`accessToken`），响应里多为下划线（`client_id`、`page_code`、`openid`）。

> 安全提醒：`client_secret` 只在本机环境变量中使用；不要把密钥、Token、完整回调查询串截图发群或写进共享的 Postman Cloud 集合。

---

## 1. `GET /authorize` — 发起授权（浏览器 / 看 302）

```http
GET https://192.9.230.21:19089/oauth2Server/oauth2/authorize?response_type=code&client_id=demo_client_b&redirect_uri=http%3A%2F%2F192.9.230.21%3A18085%2Fapi%2Fauth%2Fcallback&state={{state}}
```

- 参数：`response_type=code`、`client_id=demo_client_b`、`redirect_uri=http%3A%2F%2F192.9.230.21%3A18085%2Fapi%2Fauth%2Fcallback`（URL 编码形式如上）、`state={{state}}`。
- **不传 `page_code`**（登记 `authMode=1`，普通单点登录；页面受控模式才需要传）。
- **URL 里不得出现 `client_secret`**。
- API 工具中关闭“自动跟随重定向”，可看到三类 302 的 `Location`：
  1. 无 `SSO_SID` → 302 到门户登录页（带 `?_sso={pendingId}`），用浏览器打开该地址登录；
  2. 已有 `SSO_SID` → 302 回 `http://192.9.230.21:18085/api/auth/callback?code=...&state=...`，从地址栏复制 `code` 填入 `{{code}}`；
  3. 被拒 → 回跳带 `error=access_denied` / `invalid_request` / `too_many_attempts`。
- `client_id` 或 `redirect_uri` 与登记不符 → 直接 HTTP 400 JSON（`invalid_client`），不会跳转。
- 同一 `client_id + state` 无会话重试默认第 3 次被拒（`too_many_attempts`），**每次测试换新 `state`**。

### Apifox / Postman 填写提示（实际操作常见坑）

1. **协议与 SSL 证书**：清单按 `https://192.9.230.21:19089/oauth2Server/oauth2` 书写；请按 19089 实际监听协议选用 `http://` 或 `https://`（自签 HTTPS 需在 Apifox「设置」里关闭 **SSL 证书验证**；若出现 `SSL routines:WRONG_VERSION_NUMBER`，说明协议错配或代理转发协议不一致，见第 2 节提示 3）。无论 SSO 用哪种协议，`redirect_uri` 解码后必须**仍然等于登记的 `http://192.9.230.21:18085/api/auth/callback`**（`sysAddress + callbackAddress`），否则返回 400 `invalid_client`。
2. **`state` 填什么**：客户端后端生成的一次性随机串，服务端只校验长度 **16–512 位**、不校验内容（真实系统里它会与浏览器会话绑定，回调时一次性消费）。Apifox 模拟时随便填一个 ≥16 位的串即可，例如 `ApifoxState202612290001`；也可在环境变量里设 `{{state}}`，或用前置脚本每次自动生成：
   ```js
   pm.environment.set("state", "ApifoxState" + Date.now() + Math.random().toString(36).slice(2, 8));
   ```
   **每次重新测试都要换新值**，否则同一 `client_id + state` 无会话重试超限（`too_many_attempts`）。
3. **`redirect_uri` 要不要编码**：Query 参数值里的 `:` `/` 按规范需 URL 编码一次，但 **Apifox/Postman 的 Params 表格会自动编码**——因此在表格的“参数值”里应填**未编码的原值** `http://192.9.230.21:18085/api/auth/callback`，工具会自己生成 `%3A%2F%2F`；如果手动填了 `%3A%2F%2F`，要检查实际请求 URL 是否被二次编码成 `%253A%252F%252F`（二次编码会被服务端判为与登记不匹配，400 `invalid_client`）。若直接把整条 URL 粘到浏览器地址栏或 curl 里，则写编码一次的形式：`redirect_uri=http%3A%2F%2F192.9.230.21%3A18085%2Fapi%2Fauth%2Fcallback`。
4. **重定向与“空响应”**：Apifox 关闭“自动跟随重定向”后，`/authorize` 返回 **302 + 空 Body 是正常的**（302 的跳转地址放在响应头 `Location`，不是响应体），切到「响应头」查看 `Status: 302` 和 `Location`；开启“自动跟随重定向”后返回门户登录页 HTML 同样正常，说明 `client_id` / `redirect_uri` 校验通过、待办 `pending` 已保存（若登记不匹配会直接 400 `invalid_client`，不会跳登录页）。**登录动作仍需用浏览器打开 `Location` 完成**，再从浏览器回调地址栏复制 `code`（Apifox 跟随重定向拿不到地址栏里的 `code`）。

---

## 2. `POST /token` — 授权码换令牌

`Content-Type: application/x-www-form-urlencoded`（Apifox 选 **Body → x-www-form-urlencoded**）

```http
POST https://192.9.230.21:19089/oauth2Server/oauth2/token

grant_type=authorization_code
&client_id=demo_client_b
&client_secret={{client_secret}}
&code={{code}}
&redirect_uri=http://192.9.230.21:18085/api/auth/callback
```

对应 `SsoClient.exchangeCode()`。预期 `result`：

```json
{
  "access_token": "...", "refresh_token": "...", "token_type": "Bearer",
  "expires_in": 7200, "refresh_expires_in": 14400,
  "client_id": "demo_client_b", "scope": "...",
  "openid": "9001", "page_code": null
}
```

- 核对 `client_id == "demo_client_b"`、`page_code` 为空（普通单点登录）；把 `access_token`、`refresh_token`、`openid` 回填到环境变量。
- `code` 一次性、默认 60 秒有效；`redirect_uri` 必须与第 1 步、平台登记完全相同。

### Apifox 实测提示（/token 常见三个坑）

1. **Body 类型选 `x-www-form-urlencoded`，不是 `form-data`**：客户端 `SsoClient.postForm()` 发的是 `application/x-www-form-urlencoded`；Apifox 的 `form-data` 是 multipart，容易与服务端解析方式不一致。
2. **`code` 别被客户端 demo 抢先消费**：如果浏览器真的访问了 `http://192.9.230.21:18085/api/auth/callback?code=...`，且 18085 上正跑着 `sso-client-demo`，demo 后端会立刻用这个 `code` 换令牌并 303 跳走，之后你再在 Apifox 用同一个 `code` 就会得到 `invalid_grant`。正确做法是**从 `/authorize` 的 302 `Location` 中直接复制 `code`**（不让浏览器真正访问回调），或临时停掉 18085 上的 demo 服务。也要确认粘贴的 `code` 完整、未超时（60 秒内）。
3. **SSL 报错 `WRONG_VERSION_NUMBER`**：形如 `write EPROTO ... SSL routines:WRONG_VERSION_NUMBER` 表示用 HTTPS 连了 HTTP 端口（或 Apifox 代理转发时协议错配），请求根本没发到 SSO，与参数无关。先确认 19089 实际监听的协议：若是 HTTP，把前缀改成 `http://`；若 Apifox 开启了自定义代理，先关掉代理直连重试。

---

## 3. `POST /token` — 刷新令牌

`Content-Type: application/x-www-form-urlencoded`

```http
POST https://192.9.230.21:19089/oauth2Server/oauth2/token

grant_type=refresh_token
&client_id=demo_client_b
&client_secret={{client_secret}}
&refresh_token={{refresh_token}}
```

对应 `SsoClient.refresh()`，响应结构与第 2 步相同。

- 成功后 **access_token 与 refresh_token 都变化**，旧 `refresh_token` 立即作废；**不要拿旧值重发**，重放会撤销整个令牌族，导致第 2 步刚拿到的令牌一起失效。
- 刷新失败常返回 HTTP/业务 `code=400`；通信异常（5xx / 超时）不能当成“令牌无效”静默放行。

---

## 4. `POST /checkAccessToken` — 实时校验令牌

`Content-Type: application/json`（Apifox 选 **Body → raw → JSON**）

```json
{
  "clientId": "demo_client_b",
  "clientSecret": "{{client_secret}}",
  "accessToken": "{{access_token}}"
}
```

**不传 `pageCode`**（`authMode=1` 普通单点登录；页面受控模式才必传）。

预期 `result`：

```json
{
  "active": true,
  "uid": "9001",
  "client_id": "demo_client_b",
  "page_code": null,
  "expires_in": 7000
}
```

判定全部满足才算有效：外壳 `success==true && code==200`、`active==true`、`client_id == "demo_client_b"`、`uid` 等于第 2 步 `openid`、`page_code` 为空。

> 无效令牌常见响应是 **HTTP 200 + 业务 `code=500`、`success=false`、`result.active=false`**，不是 HTTP 401；不要把 HTTP 200 当成有效。

---

## 5. `POST /getUserInfoByOauth2` — 获取用户资料

`Content-Type: application/x-www-form-urlencoded`

```http
POST https://192.9.230.21:19089/oauth2Server/oauth2/getUserInfoByOauth2

client_id=demo_client_b
&client_secret={{client_secret}}
&tokenValue={{access_token}}
```

注意字段名是 `tokenValue`（不是 `access_token`），且用表单提交。预期 `result` 包含：

| 字段 | 说明 |
| --- | --- |
| `id` | 平台用户编号，必须等于第 2 步 `openid`（如 `9001`） |
| `userCode` / `name` / `companyCode` | 用户编码、姓名、单位编码 |
| `enableStatus` | `1` 为启用，否则客户端应拒绝建会话 |
| `externalUserId` | 本客户端 `externalAccountRequired=false`，**本次测试不会出现该字段，也不校验它** |

> **Apifox 提示**：请求 URL 就是接口地址本身，**不要带 `/authorize` 那串 query 参数**（`response_type`、`redirect_uri`、`state` 对它无意义；尤其 query 里的 `client_id` 会和表单里的 `client_id` 重名，被 Spring 合并成 `demo_client_b,demo_client_b` 导致 401「客户端认证失败」）；也**不要加门户的 `x-access-token` 头**——SSO 协议接口只认表单里的 `client_id` + `client_secret` + `tokenValue`。

---

## 6. `POST /logout` — 撤销本客户端令牌（仅退出本系统）

`Content-Type: application/json`

```json
{
  "clientId": "demo_client_b",
  "clientSecret": "{{client_secret}}",
  "accessToken": "{{access_token}}"
}
```

预期 `result`：`{ "revoked": true }`。

只撤销该令牌所属 Token family，**不清除平台 `SSO_SID`**；撤销后再调第 4 步 `/checkAccessToken` 应返回 `active=false` / `code=500`，但浏览器带着 `SSO_SID` 重新访问第 1 步 `/authorize` 仍可免密签发新 `code`。

**和 `GET /logout` 的区别**：POST 是**后端对后端**，只需客户端凭据 + `accessToken`，不需要浏览器也不需要 `SSO_SID`，只撤这一个令牌族、不改门户登录态，返回 200 JSON（幂等，重复调用不报错）；GET 是**浏览器顶层导航**，靠浏览器自动带出 `SSO_SID`，清 Cookie、销毁全局会话并撤销该用户在该客户端的令牌族，返回 302。

**用 curl 测 POST**（`access_token` 用第 2 步或刷新后的有效值）：

```bash
curl -i --request POST 'http://127.0.0.1:19089/oauth2Server/oauth2/logout' \
  --header 'Content-Type: application/json' \
  --data '{"clientId":"demo_client_b","clientSecret":"<从.env复制>","accessToken":"<access_token>"}'
```

预期 `200 {"success":true,"code":200,"result":{"revoked":true}}`；随后用同一个 `accessToken` 调 `/checkAccessToken` 应返回 `code=500`，用管理端 `clientUserStatus` 查该用户 `active_count` 变为 0。

---

## 7. `GET /logout` — 全局单点退出（浏览器整页导航）

```http
GET https://192.9.230.21:19089/oauth2Server/oauth2/logout?client_id=demo_client_b&post_logout_redirect_uri=http%3A%2F%2F192.9.230.21%3A18085%2F
```

- `post_logout_redirect_uri` 解码后为 `http://192.9.230.21:18085/`，与登记 `sysAddress` 严格同源（协议、主机、端口一致）；换端口或换主机都会返回 400。
- 必须在**浏览器地址栏**打开（或由客户端后端 302 过去）：平台销毁全局会话、清 `SSO_SID` Cookie、撤销该客户端令牌族，再 302 回 `http://192.9.230.21:18085/`。之后浏览器再访问第 1 步 `/authorize` 会跳门户登录页要求重新输入密码。

### 用 curl / Apifox 验证时的注意点

- `post_logout_redirect_uri` 的同源校验只比对**协议、主机、端口**，不要求末尾 `/`；因此 `http://127.0.0.1:18085` 与 `http://127.0.0.1:18085/` 只要与登记的 `sysAddress` 同源都可通过（400「登出重定向地址未登记」才是不同源）。
- **不要用 `--location` / 开启“自动跟随重定向”来判断退出是否成功**：SSO 返回的是 302 + `Set-Cookie: SSO_SID=...`（清除指令），跟随之后拿到的是客户端首页 HTML（例如业务系统 B 的 `index.html`），看不到清 Cookie 的关键信息。
- 正确检查方式：`curl -i`（**不带 `-L`**）调用该地址，应看到 `HTTP/1.1 302`、`Location: <post_logout_redirect_uri>` 和清除 `SSO_SID` 的 `Set-Cookie` 头；再配合保存了登录 Cookie 的 Cookie Jar（`-b`/`-c`）或直接用浏览器登录一次后访问该地址，随后重新访问 `/authorize`，若跳门户登录页要求重新输密码，才说明全局会话确实被销毁。
- 请求无需 `client_secret`、无需 `x-access-token`（门户 JWT）、无需 JSON Body；额外头可以全部删掉。

### 三层“退出”接口别混淆，以及 `SSO_SID` 怎么带、管理端怎么核对

| 层次 | 接口 | 谁调 | 是否需要 `SSO_SID` | 效果 |
| --- | --- | --- | --- | --- |
| 客户端自己的入口 | `POST /api/auth/logout/system`（demo 自定义，非协议） | 旧前端 / 客户端自己 | 否 | 客户端后端清理本地会话，并调用下一行 SSO 接口 |
| **SSO 协议：仅退本系统** | `POST {baseUrl}/logout`（JSON：`clientId/clientSecret/accessToken`，见第 6 节） | 客户端后端 | 否 | 真正撤销该客户端令牌族；**门户全局会话仍在**，再进本系统可免密 |
| **SSO 协议：全局退出** | `GET {baseUrl}/logout`（见第 7 节） | **浏览器顶层导航**（或保存了 `SSO_SID` 的 HTTP 客户端，如 Apifox 的 Cookie 存储里已有该 Cookie） | 是，由持有该 Cookie 的客户端按主机+路径自动带出 | 清 `SSO_SID`、销毁全局会话、撤销该客户端令牌族；之后访问 `/authorize` 需重新输密码 |

> **Apifox / curl 调 `GET /logout` 到底退没退？** 看服务端有没有收到 `SSO_SID`：服务端 `SsoCookie.readSid(request)` 为空时只会下发清除 Cookie 的 `Set-Cookie` 并 302，**不会撤销任何全局会话**（SSO 日志 `[SSO-ClientLogout] ... sub=null, revokedClientFamilies=0`）。判断方法是看 Apifox「实际请求」请求头里有没有 `Cookie: SSO_SID=...`（或 Apifox Cookies 面板里该主机是否有 `SSO_SID`）。另外，重新授权“要登录”不等于全局退出成功：在 Apifox/curl 里测 `/authorize` 本来就没有 `SSO_SID`，必然要求登录；且注意 `127.0.0.1`、`localhost`、`192.9.230.21` 是不同主机名，`SSO_SID` 互不共享。

**浏览器验证全局退出的四步（本机示例，同一浏览器、全程统一用 `127.0.0.1`，且门户登录页与 SSO 必须同主机名）**

> **先确保门户登录页与 SSO 同主机名**：若 `sso.portal-login-url` 是 `http://localhost:18086/login` 而 SSO 在 `http://127.0.0.1:19089`，`SSO_SID` 会写在 `localhost` 主机名下，SSO 在 `127.0.0.1` 读不到，表现为“输入账号密码后仍然反复要求登录”。把 SSO 的 `sso.portal-login-url` / `sso.portal-post-logout-url`（配置 `SSO_PORTAL_BASE_URL`）改成与 SSO 相同的主机名（如 `http://127.0.0.1:18086`），或所有地址统一用 `localhost`。

> **不要直接手输 `/authorize?...&state=任意值` 验证完整流程**：`state` 必须是客户端后端通过登录守卫（访问 `/pages/orders` 等受保护页面）时写入其会话的，手输的 `state` 在后端会话里不存在，回调会被客户端以 `400 {"message":"登录事务不存在、过期或已使用"}` 拒绝。手输 `/authorize` 只适合单看“是否免密 302 出 code”。

1. **从客户端页面入口登录建立 `SSO_SID`**：浏览器打开 `http://127.0.0.1:18085/pages/orders`（或首页点【订单查询】）→ 客户端后端生成 `state` 并存会话 → 302 到 SSO → 302 到门户登录页登录 → 最终回到订单页。
   **怎么确认 `SSO_SID` 已写入**（三种，任选；`/token` 的响应**不会**下发这个 Cookie，Cookie 只在门户 `/sys/login` 响应里写）：
   - **最直接**：点另一个受保护页面（如 `/pages/reports`）或刷新订单页，若**不再要求登录、直接进入页面**，就证明 `SSO_SID` 存在且已带上；
   - **Network**：F12 → Network 勾选 Preserve log，过滤 19089，点一次 `/oauth2Server/oauth2/authorize` 请求看 Request Headers 里是否有 `Cookie: SSO_SID=...`；再点门户 `/sys/login` 请求看 Response Headers 是否有 `Set-Cookie: SSO_SID=...; Path=/oauth2Server/oauth2; ...`；
   - **Cookies 面板**：Application → Cookies 左侧树要选 **`http://127.0.0.1:19089`**（或门户端口 `10088`）那一项，不是 `127.0.0.1:18085`——`SSO_SID` 的 Path 是 `/oauth2Server/oauth2`，在 18085 的回调页面 origin 下不显示属于正常现象；也可在 `chrome://settings/content/all` 搜 `127.0.0.1` 查看（HttpOnly，`document.cookie` 看不到是正常的）。
2. **对照：Apifox 不带 `SSO_SID` 的 `GET /logout` 应不影响浏览器**：用 Apifox 再发一次 `GET http://127.0.0.1:19089/oauth2Server/oauth2/logout?client_id=demo_client_b&post_logout_redirect_uri=http://127.0.0.1:18085`，SSO 日志应仍是 `sub=null, revokedClientFamilies=0`；随后浏览器新标签访问 `http://127.0.0.1:18085/pages/orders`，应**免密直接进入**，说明全局会话还在。
3. **浏览器亲自访问 `GET /logout`**：地址栏打开 `http://127.0.0.1:19089/oauth2Server/oauth2/logout?client_id=demo_client_b&post_logout_redirect_uri=http%3A%2F%2F127.0.0.1%3A18085`（或点客户端页面【退出整个服务】）→ 浏览器跳回 `http://127.0.0.1:18085`。此时 SSO 日志应变为 `sub=<平台用户id>, revokedClientFamilies>=1`，且 DevTools 里 `SSO_SID` 消失。
4. **再次授权应要求登录**：浏览器访问 `http://127.0.0.1:18085/pages/orders` → 应 302 到门户登录页要求重新输密码。管理端 `GET /common/sysSso/clientUserStatus?clientId=demo_client_b&userId=1878695833983819778` 的 `active_count` 应为 0（`userId` 传平台用户 ID 即 `sub`，不是用户名 `sac`；也可省略 `userId` 查全部）。

> 注意：Apifox 的 Cookie 存储与浏览器互相独立，Apifox 调 `/logout` 清不掉浏览器 Cookie；浏览器若开了无痕窗口，关窗就走，别拿来当“退出成功”的证据。

**`SSO_SID` 不需要、也无法由客户端代码“知道并附带”**——完整机制如下（代码见 `jeecg-module-system/.../LoginController.attachSsoSession()` 与 `sac-module-sso/.../SsoCookie.java`）：

1. **谁写、存在哪**：用户在门户登录页提交 `POST /sys/login`，门户后端在原有 JWT 登录成功之后调 SSO 创建全局会话，并在这条登录响应里下发 `Set-Cookie: SSO_SID=<sid>; Path=/oauth2Server/oauth2; Max-Age=...; HttpOnly; SameSite=Lax`。**没有 `Domain` 属性**，所以是 host-only Cookie，绑定到浏览器地址栏访问的**主机名**（如 `127.0.0.1` 或 `192.9.230.21`），**与端口无关**。Cookie 存在**浏览器的 Cookie 存储**里，`HttpOnly` 表示前端 JS 读不到；门户另下发了一个 `Path=/` 的引用 Cookie 供自己下次登录找回旧 sid，SSO 只认 `SSO_SID` 这一个。
2. **GET 访问时为什么会自动带上**：浏览器发请求时按「主机名 + Path + SameSite」决定附带哪些 Cookie。`GET http://127.0.0.1:19089/oauth2Server/oauth2/logout?...` 的主机名 `127.0.0.1` 与门户登录响应一致（端口 19089 与门户 10088 不同不影响），路径以 `/oauth2Server/oauth2` 开头，因此浏览器自动在请求头加 `Cookie: SSO_SID=<sid>`；SSO 用 `SsoCookie.readSid(request)` 读到它并 `sessionService.revoke(sid)` 销毁全局会话。
3. **为什么必须浏览器顶层导航**：`SameSite=Lax` 允许跨站**顶层 GET 导航**携带 Cookie，但跨站 XHR/fetch 不带；且只有顶层导航才会让浏览器换地址、处理 `Set-Cookie` 清除与 302 回跳。`router.push` 不发请求；XHR 收到 302 只默默跟随、不改地址栏。
4. **curl 怎么模拟**：先 `curl -c cookies.txt` 走一遍门户登录保存 Cookie Jar，再 `curl -b cookies.txt -i` 调 `GET /logout` 才能带上 `SSO_SID`。不带 Cookie Jar 的 curl 虽然也返回 302 + 清除 Cookie 的 `Set-Cookie`，但服务端读到的 `sid` 为空，**并没有真正撤销任何全局会话**。

**管理端核对接口**（需管理端登录态与 `common:sys_sso:edit` 权限，非 SSO 协议接口；本机管理端示例端口为 `10088`，现场以管理端实际入口为准）：

```http
GET http://127.0.0.1:10088/common/sysSso/clientUserStatus?clientId=demo_client_b&userId=1878695833983819778
```

- `userId` 传的是**平台用户 ID（令牌里的 `sub`，形如 `1878695833983819778`）**，不是用户名 `sac`——传用户名会因索引键不匹配返回 `active_count=0`，误以为已退出。省略 `userId` 可查该客户端全部活跃授权，响应里 `families[].user_id` 就是实际的 `sub`。
- 返回 `online`、`active_count` 和 `families`；每条含 `family_id`、`client_id`、`user_id`(`sub`)、`sid`、`page_code`、`auth_mode`、`issued_at`、`expires_at`、`remaining_seconds`、`refresh_remaining_seconds`。**不含 `access_token` / `refresh_token` 明文**（令牌只存 B 后端会话，浏览器与前端看不到；要拿令牌只能在 Apifox 走一遍 `/token`）。`families[].sid` 即该会话的 `SSO_SID` 值，可用来与浏览器 Cookie 对照（仅本地调试，勿外传）。
- `active_count=0` 说明**该客户端令牌族已清空**（本系统退出或全局退出都会使它变 0），但它**不证明门户 `SSO_SID` 已清除**——当前没有对外公开的“查某用户 `SSO_SID` 是否还在”的管理接口，确认门户登录态也失效仍以浏览器访问 `/authorize` 是否跳登录页为准。

管理端另提供强制撤销接口（同样不动门户登录态，用户再进本系统会静默重新授权，故不等同于全局退出）：`POST /common/sysSso/revokeClientUserTokens`（`{clientId,userId}`）、`POST /common/sysSso/revokeClientTokens`（`{clientId}`）、`POST /common/sysSso/revokeFamily`（`{familyId}`）。

---

## 8. 推荐的串联测试顺序

1. 浏览器打开第 1 步 `/authorize` 地址（`{{state}}` 每次换新），登录门户后从回调 URL 复制 `code` 填入 `{{code}}`。
2. Apifox 发第 2 步 `POST /token`，把 `access_token`、`refresh_token` 回填环境变量。
3. 发第 4 步 `/checkAccessToken`，确认 `active=true` 且 `uid == openid`、`page_code` 为空。
4. 发第 5 步 `/getUserInfoByOauth2`，确认 `id == openid`、`enableStatus == 1`。
5. 发第 3 步刷新（用旧 `refresh_token`），用新 `access_token` 再跑一次第 4 步；**不要再复用旧 `refresh_token`**。
6. 发第 6 步 `POST /logout`，再跑第 4 步确认已失效。
7. 浏览器打开第 7 步 `GET /logout`，随后再访问第 1 步确认需要重新登录。

## 9. 与另外两种模式的参数差异（本客户端不适用，备查）

| 维度 | 本次 `demo_client_b`（`authMode=1`, 必绑关） | 页面受控 `authMode=0` | `SSO_ONLY` + 外部账号必绑 |
| --- | --- | --- | --- |
| `/authorize` | 不传 `page_code` | **必传 `page_code`**（如 `B_PAGE_01`） | 不传 `page_code`；未绑定回跳 `error=access_denied` |
| `/checkAccessToken` | 不传 `pageCode`，`result.page_code` 为空 | **必传 `pageCode`**，响应 `page_code` 必须等于当前页 | 不传 `pageCode` |
| `/getUserInfoByOauth2` | 无 `externalUserId`，不校验绑定 | 无 `externalUserId` | **多返回 `externalUserId`**，客户端据此校验本地账号是否启用 |

## 10. 常见失败排查

| 现象 | 先查什么 |
| --- | --- |
| `/authorize` 返回 400 `invalid_client` | `client_id` 是否已启用、`redirect_uri` 是否与 `sysAddress + callbackAddress` 逐字一致 |
| 授权回跳 `error=invalid_page` | 服务端为页面受控但没传 `page_code`（本客户端 `authMode=1` 不会触发） |
| 授权回跳 `error=access_denied` | 用户被停用；绑定模式下未完成绑定（本客户端必绑关闭，不触发） |
| `/token` 400 `invalid_grant` | `code` 已被消费/超过 60 秒、`redirect_uri` 与发授权时不一致、或 `refresh_token` 被重放导致令牌族撤销 |
| `/checkAccessToken` `code=500` / `active=false` | 令牌过期、被撤销、全局会话已失效；按“刷新一次 → 失败则重新授权”处理 |
| HTTP 401 `客户端认证失败`（`/token`、`/checkAccessToken`、`/getUserInfoByOauth2`、`POST /logout`） | 服务端 `clientService.authenticate(clientId, clientSecret)` 失败：**与 `tokenValue` 无关**。若 `/checkAccessToken` 用同一对凭据已通过，可排除密钥问题；此时重点查**表单接口是否误带了 `/authorize` 的 query 参数**（尤其 URL 里又有一个 `client_id`，会与 form 的 `client_id` 重复，Spring 把同名多值合并为 `demo_client_b,demo_client_b` 导致认证失败）。否则再核对 `client_secret` 是否与平台当前生效密钥一致、是否多拷空格或特殊字符被转义 |
| HTTP 401 `Token无效或页面权限已失效` | 客户端凭据已通过，问题在 `tokenValue`：令牌过期/撤销、全局会话失效或页面权限变更 |
| `POST /logout` 后 `clientUserStatus` 返回 `online=false, active_count=0` | **正常，说明撤销生效**：`POST /logout` 会 `revokeByAccessToken` 撤销该令牌族（普通 SSO 全系统只有 1 组），所以该客户端活跃数归零；“仅退本系统”的“仅”指不动门户 `SSO_SID`，不是保留令牌。核对方法：看 `POST /logout` 响应的 `result.revoked`——`true` 表示撤销的正是活跃令牌；`false` 表示这枚 `accessToken` 已失效（如被刷新轮换/已撤销），此时若查询原本就是 0，说明它并非当前活跃令牌（撤销前先查一次应为 1 才有对照）。撤令牌族不会清门户登录态（`families[].sid` 才是该会话的 `SSO_SID`，`POST /logout` 不碰它）。 |
| `GET /logout` 400 | `post_logout_redirect_uri` 与 `sys_address` 不同源，或 `client_id` 不对 |
| 连不上 / 5xx / 超时 | 浏览器与后端都要能按现场实际协议访问 `192.9.230.21:19089`（HTTP 或 HTTPS）；按 [SSO 接入改造分步指南](../外部系统接入/SSO接入改造分步指南.md) 0.3.1 节核对两组地址：门户登录页与 SSO 同主机名，客户端入口、登记地址、回调一致（客户端可独立部署，不需要与 SSO 同主机） |
