# SSO 接入改造分步指南（普通单点登录）

本文是这个仓库里的一份“从零讲起”的接入文档：先带第一次接触仓库的人认识示例和术语，再列出平台提供的全部 SSO 接口，最后按 10 个步骤说明怎样把已有业务系统改造成能接入一体化平台统一登录。

适合谁读：

- **首次接触本仓库的开发者**：读第 0 部分（仓库是什么、怎么跑起来、术语）和第 1 部分（接口），再按第 2 部分动手。
- **要改造自己业务系统的接入方**：先看下面的“接入改造总览”，再看第 1 部分接口清单和第 2 部分每一步的示例代码（基于示例客户端按本模式精简，标注了完整类 / 核心方法 / 业务示例 / 可选功能）。
- **平台管理员**：可重点看第 0 部分的地址约定和 `sql/` 脚本说明。
- **前端开发者**：前端不必参与 SSO 流程；是否要改前端，只需看第 2 部分之后的“前端对接要求（单独小节）”。

> 配套文档：协议原文见 [SSO 协议摘要](../原理与参考/SSO协议摘要.md)；本机跑通示例见 [示例客户端快速运行](../示例操作/示例客户端快速运行.md)；配置与部署地址见 [配置与访问地址](../原理与参考/配置与访问地址.md)。另两种模式各有分步指南：[页面受控接入改造分步指南](页面受控接入改造分步指南.md)、[外部账号绑定接入改造分步指南](外部账号绑定接入改造分步指南.md)；要用 Postman / Apifox / curl 直接发请求联调，见 [SSO 接口 API 工具测试清单](../原理与参考/SSO接口API工具测试清单.md)。

---

## 接入改造总览（先读这一节）

### 我要改什么：改造范围表

| 原系统功能 | 接入后如何处理 | 是否需要改造 |
| --- | --- | --- |
| 原登录页面 | 未登录时由后端 302 到平台登录，不再展示自己的登录页 | **需要**（入口改为整页跳转） |
| 用户名密码校验 | 身份认证由平台完成，客户端不接触密码 | **需要**（停用原登录接口） |
| 用户表 | 继续使用现有用户表 | 按需（新系统可直接用平台用户编号） |
| 角色权限 | 继续由本系统管理 | 保留 |
| 数据权限 | 继续由本系统管理 | 保留 |
| 登录会话 | 增加平台身份与令牌存储（`HttpSession`） | **需要** |
| 页面访问 | 增加统一登录守卫（每次请求实时校验） | **需要** |
| 业务接口 | 增加统一登录守卫（未授权返回 401 + `loginUrl`） | **需要** |
| 固定回调 | 新增 `GET /api/auth/callback` | **需要** |
| 退出登录 | 对接平台注销能力（本地退出建议做，全局退出可选） | 按需 |

### 双方职责

| 角色 | 负责什么 |
| --- | --- |
| 平台管理员 | 登记客户端（系统地址、固定回调、认证模式 `SSO_ONLY`、必绑关闭），交付 `client_id` / `client_secret` / 测试账号，保证门户登录页与 SSO 授权入口同主机名 |
| 接入方后端 | 配置参数、封装 7 个接口、保存登录事务与令牌、实现守卫 / 固定回调 / 刷新 / 退出，按本地权限放行 |
| 接入方前端 | 只做整页导航：进入受保护页面、不拦截回调、全局退出时整页跳到 `logoutUrl`（详见“前端对接要求”） |

### 接入前向平台申请的资料

1. 认证接口前缀（如 `http://192.9.230.21:19089/oauth2Server/oauth2`）与门户登录页 URL；
2. 客户端登记：系统地址 `sysAddress`、固定回调路径 `/api/auth/callback`、模式 `SSO_ONLY`、`externalAccountRequired=false`；
3. `client_id`、`client_secret`（明文只在创建/重置时显示一次，立刻存入配置）；
4. 至少一个平台测试账号（已有本地账号体系时再准备一个未对应本地账号的对照用户）。

### 本文怎么读

第 0 部分讲清楚术语、凭证分工、地址约定和怎么把示例跑起来；第 1 部分是 7 个接口的请求、响应与判定规则；第 2 部分按 10 步改造（步骤 9 退出为可选）；之后是前端对接要求、自查表与附录。示例代码基于 Java 8 + Spring Boot 2.7 编写，每段标注了源码路径与用途（标签含义见第 2 部分开头）。

---

## 第 0 部分：先看懂这个仓库

### 0.1 这个仓库是什么

**`sso-client-demo` 是一个“接入方（客户端）侧”的示例应用**，演示一个已有的业务系统如何接入一体化平台的单点登录（SSO）：

- 用户在**一体化平台门户**登录（账号密码在平台输入，客户端不接触密码）；
- 平台认证服务发一次性授权码回跳客户端；
- 客户端**后端**用授权码换令牌、校验令牌、取用户信息，建立本地登录会话；
- 之后客户端按自己的角色和业务规则决定用户能看什么、能操作什么。

仓库里的运行结果在浏览器里叫 **“业务系统 B”**（首页标题），所以下文说 **“客户端系统”“B 系统”“接入方系统”是同一个意思**；说 **“平台”“一体化平台”“SSO”** 也是同一个意思。

示例包含三个业务页面：`订单查询`（`/pages/orders`）、`经营报表`（`/pages/reports`）、`运维控制台`（`/pages/operations`）；页面编码分别为 `B_PAGE_01`、`B_PAGE_02`、`B_PAGE_03`。普通单点登录模式下这些编码不会发给平台，页面权限完全由客户端自己判断；页面受控模式下它们才会参与授权。

> 重要区分：**示例客户端**只是可运行、可照抄的参考实现；**你的业务系统**才是真正要改造的对象。第 2 部分的示例代码基于示例客户端（Java 8 + Spring Boot 2.7）并按普通单点登录做了精简，每段标注了源码路径和用途：标注“完整类”的可复制后调整包名使用，标注“核心方法”的需结合你们自己的工程结构集成，标注“业务示例”的需替换成自己的实现。如果你们不是 Java/Spring 技术栈，按每一步的“要做什么”和 0.6 的流程用你们自己的框架实现，请求参数、响应字段与判定规则以第 1 部分接口清单为准即可。

### 0.2 术语表

| 名词 | 含义 |
| --- | --- |
| 一体化平台 / 平台 | 提供统一登录能力的一方 |
| 平台门户 | 平台的登录网页，用户在这里输入账号密码；与认证接口不是同一个地址 |
| 平台认证服务 / SSO | 提供 OAuth2 风格接口（`/authorize`、`/token` 等）的后端服务，本文用 `SSO_BASE` 表示其前缀 |
| 客户端系统 / B 系统 | 要接入的业务系统。本仓库的示例就是它的样板 |
| `client_id` | 平台为客户端分配的编号，可公开；出现在授权地址里 |
| `client_secret` | 客户端密钥，**只允许客户端后端持有**，绝不能出现在浏览器、前端代码、日志里 |
| 授权码 `code` | 平台回跳时带的一次性凭证，默认 60 秒有效、只能用一次，只能由后端兑换 |
| `state` | 客户端后端生成的一次性随机值，和当前浏览器会话绑定，用于防止登录请求被伪造/串号，并找回用户原本要访问的页面 |
| `access_token` | 访问令牌，后端保存，用于向平台校验授权和获取用户信息 |
| `refresh_token` | 续期令牌，后端保存。刷新后新旧令牌都变化，旧值立刻作废，重放会撤销整组授权 |
| 固定回调 | 平台登录后浏览器跳回的客户端地址，如 `/api/auth/callback`。一个客户端只登记这一个回调 |
| `SSO_SID` | 平台全局会话的浏览器 Cookie（平台侧） |
| `B_DEMO_SESSION` | 示例客户端本地会话 Cookie 的名称（客户端侧），与 `SSO_SID` 相互独立 |
| 系统地址 `sysAddress` | 平台登记里客户端系统的对外地址，全局退出回跳必须与它同源 |

### 0.2.1 四种凭证怎么分工（最容易混淆的概念）

| 名称 | 通俗理解 | 存在哪 | 谁使用 | 失效 / 清除后 |
| --- | --- | --- | --- | --- |
| `SSO_SID` | 平台给浏览器的“已登录”手环，证明这个浏览器在门户登录过 | 浏览器 Cookie（平台主机名下，`Path=/oauth2Server/oauth2; HttpOnly; SameSite=Lax`） | 只有 SSO 服务：`/authorize`、`GET /logout` | 全局退出后消失，所有系统再访问都要重新输密码 |
| `access_token` / `refresh_token` | 平台发给客户端后端的用户令牌（通行证 + 续期券） | **只在客户端后端**（`HttpSession` 里的 `StoredToken`），浏览器、前端看不到 | 客户端后端：`/checkAccessToken`、`/getUserInfoByOauth2`；`refresh_token` 只用于刷新 | 校验返回 `code=500` → 刷新一次 → 仍失败则重新授权 |
| “本地令牌”（`StoredToken`） | 客户端后端保存的那组 `accessToken + refreshToken + 过期时间 + 持有人` 的统称；首页“有效访问令牌数”数的是它 | 客户端 `HttpSession`（`PageTokenStore`）：普通 SSO 全系统一份，页面受控每页一份 | 客户端 `PageAccessService` | 本系统退出 / 换用户时清掉 |
| `B_DEMO_SESSION` | 客户端自己的会话号（句柄），**不是令牌** | 浏览器 Cookie（客户端主机名下，HttpOnly） | 客户端后端据此找到自己的 `HttpSession` | 客户端视为未登录，重新走授权；`SSO_SID` 还在则免密回来 |

**`SSO_SID` 的“魔力”来自三点**：

1. **Cookie 里只是随机会话号**，真正的全局会话存在 SSO 服务端 Redis，`/authorize` 每次都会确认它还活着——所以踢人、过期、全局退出立刻生效；
2. **浏览器按主机名 + 路径自动带上**，`HttpOnly` 防前端脚本偷读，`SameSite=Lax` 只允许顶层导航携带——这就是“登录与全局退出必须整页导航、且门户与 SSO 必须同主机名”的根源；
3. **所有接入系统共用同一个 `SSO_SID`**：门户登录一次，各系统都能拿它换 `code` 免密进入；全局退出清掉它，所有系统同时失效。客户端后端拿不到它，所以“仅退本系统”可由后端调 `POST /logout` 完成，“全局退出”只能由浏览器带它访问 `GET /logout`。

**另外两个容易误认的东西**：`client_secret` 是客户端自己的密钥（证明“我是 B”），不是用户凭证；门户的 `x-access-token`（JWT）是门户管理端自己用的，和 SSO 协议接口无关。

> 上面只是速查版；每个凭证的写入/校验/销毁时机、Redis 存储、有效期与完整流转，详见 [SSO 原理与凭证模型](../原理与参考/SSO原理与凭证模型.md)。

### 0.3 地址约定（本文统一使用）

平台部署在 **`192.9.230.21`**，其认证接口前缀固定为 `http://192.9.230.21:19089/oauth2Server/oauth2`。示例客户端方面，本机自测用 `http://127.0.0.1:18085`（**必须与平台登记的系统地址主机名一致**；如果登记的是 `localhost`，把下文本机列的 `127.0.0.1` 全换成 `localhost`，**同一环境内绝不要混用**），现场联调示例部署在 `192.9.230.21:18085`。两套地址如下：

| 用途 | 本机运行示例 | 现场联调（本文正文默认使用） |
| --- | --- | --- |
| 平台认证接口前缀 `SSO_BASE_URL` | `http://127.0.0.1:19089/oauth2Server/oauth2` | `http://192.9.230.21:19089/oauth2Server/oauth2` |
| 平台门户登录网页 | 由平台管理员提供 | 在平台 `192.9.230.21` 上，具体 URL 由平台管理员提供 |
| 浏览器访问的客户端地址 | `http://127.0.0.1:18085` | `http://192.9.230.21:18085` |
| 平台登记的系统地址 | `http://127.0.0.1:18085` | `http://192.9.230.21:18085` |
| 平台登记的固定回调路径 | `/api/auth/callback` | `/api/auth/callback` |
| 客户端配置的完整回调 `B_CALLBACK_URL` | `http://127.0.0.1:18085/api/auth/callback` | `http://192.9.230.21:18085/api/auth/callback` |

需要记住的三条规则：

1. **认证接口前缀不是门户网页地址**。`SSO_BASE_URL` 指向 `/oauth2Server/oauth2` 结尾的接口，不是用户看到的登录页，也不是 `/internal/sso`。
2. **回调地址三处逐字一致**：平台登记的“系统地址 + 回调路径”、后端配置的 `B_CALLBACK_URL`、浏览器实际访问的主机端口。协议、主机、端口、路径任何一处不同都会失败。
3. **浏览器和后端都要能访问 `SSO_BASE_URL`**：浏览器拿它做整页跳转授权，后端拿它调 `/token` 等接口。

> 换成其他环境时，把示例 IP 和端口按现场替换，并满足下方 0.3.1 的“两组地址”。

### 0.3.1 接入前必须确认的两组地址（以及一个常见误解）

> 常见误解：“客户端必须和 SSO 部署在同一台主机，否则要上 Nginx 收口”。**这个说法不准确**：客户端完全可以部署在自己的服务器、自己的域名下。真正需要一致的是下面两组地址。

**第一组：平台侧（由平台管理员保证）**

| 地址 | 示例 | 要求 |
| --- | --- | --- |
| 门户登录接口 | `https://portal.example.com/jeecgboot/sys/login` | 与 SSO 授权入口**同 Host** |
| SSO 授权入口 | `https://portal.example.com/oauth2Server/oauth2/authorize` | 能收到门户写入的 `SSO_SID` |

原因：门户登录成功后写入 `SSO_SID` Cookie（`Path=/oauth2Server/oauth2; HttpOnly; SameSite=Lax`），SSO 的 `/authorize` 靠它识别已登录浏览器。Cookie 按主机名隔离、不按端口隔离，所以门户与 SSO 必须同 Host。平台配置 `sso.portal-login-url`（环境变量 `SSO_PORTAL_BASE_URL`）也要用同一个主机名——本机常见坑是 SSO 用 `127.0.0.1`、门户登录页配成 `localhost`，`SSO_SID` 写到另一个主机名下，表现为登录后仍反复跳登录页。

**第二组：客户端侧（由接入方保证）**

| 地址 | 示例 | 要求 |
| --- | --- | --- |
| 用户访问的业务系统入口 | `https://orders.example.com/pages/orders` | 与客户端固定回调用一致的对外入口 |
| 平台登记的系统地址 `sysAddress` | `https://orders.example.com` | 与浏览器入口**协议、主机、端口**一致 |
| 客户端固定回调 `B_CALLBACK_URL` | `https://orders.example.com/api/auth/callback` | 等于 `sysAddress + /api/auth/callback`，逐字一致 |

原因：浏览器里有两套互不读取的 Cookie——`SSO_SID` 由 Portal 写入、只有 SSO 使用；客户端自己的会话 Cookie（如 `B_DEMO_SESSION`）由客户端写入、只有客户端使用。客户端不需要读 `SSO_SID`，SSO 也不需要读客户端会话；浏览器顶层 GET 跳转可以同时带上两边各自的 Cookie（`SameSite=Lax` 允许顶层导航携带）。**所以客户端与 SSO 不需要同源、不需要同主机，可以分别部署在不同服务器甚至不同域名下。**

**容易踩的三点**

1. 平台校验全局退出的 `post_logout_redirect_uri` 必须与登记的 `sysAddress` **协议、主机、端口严格一致**；客户端对外入口与登记地址不一致时，全局退出会被平台以 400 拒绝。
2. 固定回调必须与平台登记逐字一致；浏览器真正访问的入口不能与登记的系统地址分叉（`localhost` 与 `127.0.0.1` 不能混用）。
3. 本文为方便现场联调，示例把客户端和平台都写在 `192.9.230.21` 上（客户端 `18085`、SSO `19089`，仅端口不同）。这只是演示约定，不是接入的硬性要求。

**如果客户端在反向代理后面**：浏览器访问地址、平台登记的 `sysAddress`、`B_CALLBACK_URL` 都填代理入口地址（即浏览器看到的地址），代理再转发到实际后端（如 `127.0.0.1:18085`），保留原路径并传递 `Host`、`X-Forwarded-Proto`。客户端与平台分属不同主机或域名时，各自按上面的两组地址核对即可，不需要为了 SSO 把它们收口到同一域名。

### 0.4 仓库目录地图

| 路径 | 内容 | 先看什么 |
| --- | --- | --- |
| `README.md` | 项目总览和文档入口 | 找文档 |
| `.env.example` | 运行配置模板（`KEY=value`） | 复制为 `.env` 后填写真实值 |
| `backend/` | 后端，Java 8 + Spring Boot，端口 18085 | 见下方包说明 |
| `backend/src/main/java/com/dcs4/ssoclient/sso/` | 与平台的全部接口调用 | `SsoClient.java`（7 个接口的 HTTP 实现）、`SsoModels.java`（响应字段） |
| `backend/src/main/java/com/dcs4/ssoclient/auth/` | 登录、回调、页面守卫、会话、退出 | `PageAccessService.java`（核心流程）、`AuthController.java`（HTTP 入口）、`LoginStateStore.java`（state 存储） |
| `backend/src/main/java/com/dcs4/ssoclient/config/` | 配置读取、安全设置、异常处理 | `SsoConfig.java` |
| `backend/src/main/java/com/dcs4/ssoclient/demo/` | 示例用页面与接口 | `PageController.java`（业务页面入口）、`DemoController.java`（首页接口） |
| `backend/src/main/resources/application.yml` | 后端默认配置（端口、会话 Cookie、超时等） | 了解默认值 |
| `frontend/` | 前端，Vue 3 + Vite | `src/App.vue`（首页/退出）、`src/api.ts`（请求与 CSRF 头） |
| `scripts/` | 打包脚本 `package.ps1` / `package.sh`，把前端打进同一个 JAR | 启动示例时用 |
| `docs/` | 文档（本文件在 `docs/外部系统接入/`） | 按需查阅 |
| `docs/examples/` | 教程用扩展示例代码（如接口接入示例 `InventoryApiController.java`） | 接口接入时参考 |
| `sql/` | 平台管理员在隔离环境准备演示数据的脚本 | 客户端开发者不用改 |

推荐的后端阅读顺序：`demo/PageController.java`（浏览器怎么进入业务页）→ `auth/PageAccessService.java`（守卫、回调、刷新、退出的主流程）→ `auth/AuthController.java`（回调与退出 HTTP 入口）→ `sso/SsoClient.java`（协议调用）。对照本文第 2 部分一步步看，基本就通了。

### 0.5 五分钟把示例跑起来

需要 JDK 8、Maven、Node.js（22.18 起的 22.x，或 24.12 及以上）。首次打包需要能下载依赖。

1. 把 `.env.example` 复制为 `.env`（已有 `.env` 就编辑它），填写平台交付的值。**本机自测**（SSO、门户、示例客户端都在本机，且平台登记 `sysAddress=http://127.0.0.1:18085`）的最小配置如下（`SSO_AUTH_MODE` 模板默认是 `PAGE_CONTROLLED`，跑普通单点登录必须显式改成 `SSO_ONLY`）：

```properties
SSO_BASE_URL=http://127.0.0.1:19089/oauth2Server/oauth2
SSO_CLIENT_ID=替换为平台分配的客户端编号
SSO_CLIENT_SECRET=替换为平台交付的明文密钥
B_CALLBACK_URL=http://127.0.0.1:18085/api/auth/callback
SSO_AUTH_MODE=SSO_ONLY
SSO_REQUIRE_EXTERNAL_ACCOUNT=false
```

> **客户端侧三处必须同一主机名**：浏览器访问的 `http://127.0.0.1:18085`、平台登记的 `sysAddress=http://127.0.0.1:18085`、`.env` 的 `B_CALLBACK_URL` 都必须是 `127.0.0.1`。若你们平台登记的本来就是 `localhost:18085`，请把本机地址统一换成 `localhost` 并用 `http://localhost:18085` 访问，不要 `localhost` 与 `127.0.0.1` 混用。

平台侧还要确认：SSO 的门户登录页（`sso.portal-login-url`，环境变量 `SSO_PORTAL_BASE_URL`）与 SSO 授权入口必须同一主机名（如都用 `127.0.0.1`，不能配成 `localhost`），否则登录后 `SSO_SID` 写到 SSO 读不到的主机名下，会反复要求登录。

> **现场联调**（客户端部署在 `192.9.230.21:18085`）时：`SSO_BASE_URL=http://192.9.230.21:19089/oauth2Server/oauth2`、`B_CALLBACK_URL=http://192.9.230.21:18085/api/auth/callback`，浏览器访问 `http://192.9.230.21:18085`，平台登记 `sysAddress=http://192.9.230.21:18085`。**不要把 `192.9.230.21` 的登记地址与 `localhost` 的回调混着用**，平台会判回调地址不一致（400 `invalid_client`）。

2. 先确认本机 `java -version`、`mvn -v`、`node -v` 可用，然后在仓库根目录打包并启动：

```powershell
.\scripts\package.ps1
java -jar backend/target/sso-client-b-demo-0.1.0-SNAPSHOT.jar
```

   Linux / macOS 第一条换成 `bash scripts/package.sh`。若 Windows PowerShell 提示“无法加载文件…因为在此系统上禁止运行脚本”，改用 `powershell -ExecutionPolicy Bypass -File .\scripts\package.ps1`，或分开执行 `cd frontend; npm ci; npm run build`，再把 `frontend/dist` 复制到 `backend/src/main/resources/static`，最后 `mvn -f backend/pom.xml clean verify`。

3. 浏览器打开 `http://127.0.0.1:18085`（与平台登记同一主机名），首页出现“业务系统 B”。点击【订单查询】，首次会跳到平台登录页（如 `http://127.0.0.1:18086/login?_sso=...`），登录后回到订单页；再点【经营报表】应免密进入。回首页点【退出 B 系统】只退本地系统；点【退出整个服务】会跳平台全局退出，之后需重新登录。

更细的步骤、双进程开发（`5173` 端口 + Vite 代理 `/api`、`/pages` 到 `18085`）和各页面现象，见 [示例客户端快速运行](../示例操作/示例客户端快速运行.md)。

### 0.6 登录全流程一图看懂

```mermaid
sequenceDiagram
    autonumber
    participant U as 浏览器
    participant B as 客户端后端（如 192.9.230.21:18085）
    participant SSO as 平台认证服务（192.9.230.21:19089）
    U->>B: GET 受保护页面/接口
    B->>B: 会话里有令牌？调 /checkAccessToken 实时校验
    alt 校验通过
        B-->>U: 执行本地权限检查并返回内容
    else 无令牌或令牌失效且刷新失败
        B->>B: 生成 state，保存回跳目标（仅后端）
        B-->>U: 302 到 SSO /authorize
        U->>SSO: 登录（如尚未登录）
        SSO-->>U: 302 回 /api/auth/callback?code&state
        U->>B: GET 固定回调
        B->>B: 消费 state（一次性）
        B->>SSO: POST /token 兑换令牌
        B->>SSO: POST /checkAccessToken 校验新令牌
        B->>SSO: POST /getUserInfoByOauth2 取用户资料
        B->>B: 核对 openid、启用状态、本地账号，重建会话
        B-->>U: 303 跳回服务端记录的原路径
    end
```

图里各步骤涉及的凭证（`SSO_SID`、`code`、`access_token`/`refresh_token`、本地令牌、`B_DEMO_SESSION`）分别由谁持有、谁校验，见 0.2.1 的四行表和“魔力”说明。

---

## 第 1 部分：SSO 接口清单

本部分按“能直接照着调用”的粒度写清每个接口：请求方法、请求地址、Content-Type、参数表（类型 / 必填 / 说明 / 示例）、请求示例、成功响应示例与字段说明、失败响应与触发条件。下文参数与返回值直接用本机联调（Apifox 导出）中的真实取值：`client_id=demo_client_b`、`client_secret=DemoSecret2026!BatchTestKey888`，`code`、`access_token`、`refresh_token` 都是当时实际签发/响应的值；对应的平台登记是 `SSO_ONLY`、外部账号必绑关闭。现场联调时只需把 `192.9.230.21` 和密钥换成现场交付值，其余字段完全一致。

### 1.0 公共约定

| 项 | 说明 |
| --- | --- |
| 接口前缀 `SSO_BASE` | 现场：`http://192.9.230.21:19089/oauth2Server/oauth2`（本机示例：`http://127.0.0.1:19089/oauth2Server/oauth2`） |
| 本文演示客户端 | `client_id = demo_client_b`（平台登记 `authMode=1` 即 `SSO_ONLY`、`externalAccountRequired=false`、`sysAddress=http://192.9.230.21:18085`、`callbackAddress=/api/auth/callback`） |
| 客户端密钥 | 下文示例统一填本机联调的 `DemoSecret2026!BatchTestKey888`（即 `.env` 的 `SSO_CLIENT_SECRET`）；**现场部署换成平台交付的新密钥，不要写进前端、日志、URL** |
| 固定回调 `redirect_uri` | `http://192.9.230.21:18085/api/auth/callback`（= `sysAddress + callbackAddress`，所有接口逐字一致） |
| 调用方约束 | **只有 `GET /authorize` 和 `GET /logout` 由浏览器整页导航访问**；其余接口一律由客户端后端调用，禁止浏览器或前端脚本直调（会泄露 `client_secret` 与令牌） |
| 请求格式 | `/token`、`/getUserInfoByOauth2`：`application/x-www-form-urlencoded`（表单）；`/checkAccessToken`、`POST /logout`：`application/json`；`GET /authorize`、`GET /logout`：浏览器 Query |
| 字段命名 | 表单接口用下划线（`client_id`、`client_secret`、`grant_type`、`tokenValue`）；JSON 接口用驼峰（`clientId`、`clientSecret`、`accessToken`、`pageCode`，也兼容 `client_id` 等下划线别名）；**响应里统一下划线**（`client_id`、`page_code`、`access_token`、`refresh_token`、`expires_in`、`refresh_expires_in`、`openid`） |

**统一响应外壳**（除 `GET /authorize` 的 400 错误和 `GET /logout` 的错误外，所有接口都返回这个结构）：

```json
{
  "success": true,
  "message": "",
  "code": 200,
  "result": {},
  "timestamp": 1798544070183
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `success` | boolean | `true` 表示成功；失败为 `false` |
| `message` | string | 成功通常为空串；失败为可读提示，如 `客户端认证失败`、`Token无效或无页面权限` |
| `code` | integer | 业务码：`200` 成功；`400` 请求参数/一次性凭证错误；`401` 客户端认证失败；`500` 令牌无效或无权限（HTTP 仍为 200） |
| `result` | object / null | 各接口的数据，失败时可能为 `null` 或带 `active=false` 的对象 |
| `timestamp` | integer | 服务端时间戳（毫秒） |

**统一失败示例**：

```json
{
  "success": false,
  "message": "客户端认证失败",
  "code": 401,
  "result": null,
  "timestamp": 1798544070183
}
```

> 判定成功的条件：**同时满足 `success == true` 与 `code == 200`**；只看 HTTP 状态不够（`/checkAccessToken` 的“令牌无效”是 HTTP 200 + `code=500`）。

### 1.1 接口总览

| # | 方法 | 路径 | 调用方 | 用途 | 何时调用 | 示例代码中的方法 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | GET | `/authorize` | 浏览器顶层导航 | 发起授权，跳到平台登录页 | 未登录或授权失效时 | `SsoClient.authorizeUrl()` |
| 2 | POST form | `/token` | 客户端后端 | 授权码兑换令牌 | 固定回调中 | `SsoClient.exchangeCode()` |
| 3 | POST form | `/token` | 客户端后端 | 刷新令牌 | AccessToken 校验失效时 | `SsoClient.refresh()` |
| 4 | POST JSON | `/checkAccessToken` | 客户端后端 | 实时校验 AccessToken | 每次进入受保护页面/接口，以及回调换取令牌后 | `SsoClient.checkAccessToken()` |
| 5 | POST form | `/getUserInfoByOauth2` | 客户端后端 | 获取用户资料 | 回调建立会话前 | `SsoClient.getUserInfo()` |
| 6 | POST JSON | `/logout` | 客户端后端 | 撤销本客户端当前令牌（仅退出本系统） | 用户退出本系统时 | `SsoClient.logout()` |
| 7 | GET | `/logout` | 浏览器顶层导航 | 全局单点退出（销毁平台全局会话） | 用户点“退出整个服务”时 | `SsoClient.globalLogoutUrl()` |

---

### 1.2 `GET /authorize` — 发起授权

| 项 | 内容 |
| --- | --- |
| 用途 | 浏览器访问，SSO 判断全局会话并决定“免密签发授权码”还是“跳门户登录页” |
| 调用方 | 浏览器顶层导航（`<a href>`、`window.location.href`、后端 302）；**不是后端接口** |
| 请求地址 | `http://192.9.230.21:19089/oauth2Server/oauth2/authorize` |
| 请求格式 | Query 参数（URL 编码） |

**Query 参数**

| 参数 | 类型 | 必填 | 说明 | 示例 |
| --- | --- | --- | --- | --- |
| `response_type` | string | 是 | 固定值 `code` | `code` |
| `client_id` | string | 是 | 平台登记的客户端编号 | `demo_client_b` |
| `redirect_uri` | string | 是 | 平台登记的固定回调（`sysAddress + callbackAddress`），必须逐字一致；拼进 URL 时需 URL 编码一次 | `http%3A%2F%2F192.9.230.21%3A18085%2Fapi%2Fauth%2Fcallback` |
| `state` | string | 是 | 客户端后端生成的一次性随机串，长度 **16–512** 位；与当前浏览器会话绑定，回调时原样返回 | `ApifoxState202612290003` |
| `page_code` | string | 否 | **仅页面受控 `PAGE_CONTROLLED` 必须传**（页面编码，如 `B_PAGE_01`）；普通单点登录 `SSO_ONLY` **不要传** | `B_PAGE_01` |

**请求示例**（浏览器直接打开）：

```http
GET http://192.9.230.21:19089/oauth2Server/oauth2/authorize?response_type=code&client_id=demo_client_b&redirect_uri=http%3A%2F%2F192.9.230.21%3A18085%2Fapi%2Fauth%2Fcallback&state=ApifoxState202612290003
```

**响应（`302 Found`，无响应体，关键看 `Location`）**

| 场景 | HTTP | `Location` 或响应体 | 后续 |
| --- | --- | --- | --- |
| 浏览器已有有效 `SSO_SID`，且用户状态/权限/绑定检查通过 | 302 | `http://192.9.230.21:18085/api/auth/callback?code=sDXp6p6WmnDCslrtJj61fHScIHljEnv1gScju09oWrrmDD9tomk6Xf-eVbf9etUsRvFRy3dqgTJFQVNDmAg8Kg&state=<原state>` | 免密登录，浏览器直接到客户端回调 |
| 无 `SSO_SID` 或全局会话已失效 | 302 | `<门户登录页>?_sso=<pendingId>`（如 `http://192.9.230.21:18086/login?_sso=...`；门户地址由平台 `sso.portal-login-url` 配置） | 用户登录后由门户引导浏览器回客户端回调 |
| 用户已登录但无该客户端/页面权限、账号停用或绑定不通过 | 302 | `http://192.9.230.21:18085/api/auth/callback?error=access_denied&state=<state>` | 客户端回调提示无权限，不自动重试 |
| `response_type` 非 `code`，或 `state` 缺失/长度不在 16–512 | 302 | `.../callback?error=invalid_request&state=<state或空>` | 检查请求参数 |
| 页面受控模式下未传或传了未启用的 `page_code` | 302 | `.../callback?error=invalid_page&state=<state>` | 检查 `page_code` 登记 |
| 同一 `client_id + state` 无会话反复重试超过 3 次 | 302 | `.../callback?error=too_many_attempts&state=<state>` | 换新的 `state`、重新发起 |
| `client_id` 未登记/已停用，或 `redirect_uri` 与登记不一致 | **400** | JSON：`{"error":"invalid_client","error_description":"客户端未登记或固定回调地址不匹配"}` | 不会向未登记地址跳转 |

**成功回跳示例**：

```http
HTTP/1.1 302 Found
Location: http://192.9.230.21:18085/api/auth/callback?code=sDXp6p6WmnDCslrtJj61fHScIHljEnv1gScju09oWrrmDD9tomk6Xf-eVbf9etUsRvFRy3dqgTJFQVNDmAg8Kg&state=ApifoxState202612290003
```

**注意**：

- `code` 默认 **60 秒内有效且只能兑换一次**；`state` 本身只是原样回传，防伪造/防重放靠客户端后端保存并一次性消费（示例 `LoginStateStore`）。
- URL 中**绝不能出现 `client_secret`**；日志不要记录 `state` 和完整授权 URL。
- 用 Apifox / curl 测试时要关闭“自动跟随重定向”才能看到 `Location`；否则会跟到门户登录页 HTML。完整登录流程请从客户端页面入口（如 `/pages/orders`）发起，由客户端后端先生成 `state` 存入会话。

---

### 1.3 `POST /token` — 授权码兑换令牌

| 项 | 内容 |
| --- | --- |
| 用途 | 客户端后端用一次性 `code` 换取 `access_token` / `refresh_token` |
| 调用方 | 客户端后端（固定回调内） |
| 请求地址 | `http://192.9.230.21:19089/oauth2Server/oauth2/token` |
| Content-Type | `application/x-www-form-urlencoded`（Apifox 选 Body → **x-www-form-urlencoded**，不是 form-data） |

**Body 参数（form）**

| 参数 | 类型 | 必填 | 说明 | 示例 |
| --- | --- | --- | --- | --- |
| `grant_type` | string | 是 | 固定 `authorization_code` | `authorization_code` |
| `client_id` | string | 是 | 平台登记的客户端编号 | `demo_client_b` |
| `client_secret` | string | 是 | 客户端密钥（仅后端） | `DemoSecret2026!BatchTestKey888` |
| `code` | string | 是 | `/authorize` 回调带回的一次性授权码（一次性、60 秒有效） | `sDXp6p6WmnDCslrtJj61fHScIHljEnv1gScju09oWrrmDD9tomk6Xf-eVbf9etUsRvFRy3dqgTJFQVNDmAg8Kg` |
| `redirect_uri` | string | 是 | 与发起授权、平台登记完全相同的回调地址 | `http://192.9.230.21:18085/api/auth/callback` |

**请求示例**：

```bash
curl --request POST 'http://192.9.230.21:19089/oauth2Server/oauth2/token' \
  --header 'Content-Type: application/x-www-form-urlencoded' \
  --data-urlencode 'grant_type=authorization_code' \
  --data-urlencode 'client_id=demo_client_b' \
  --data-urlencode 'client_secret=DemoSecret2026!BatchTestKey888' \
  --data-urlencode 'code=sDXp6p6WmnDCslrtJj61fHScIHljEnv1gScju09oWrrmDD9tomk6Xf-eVbf9etUsRvFRy3dqgTJFQVNDmAg8Kg' \
  --data-urlencode 'redirect_uri=http://192.9.230.21:18085/api/auth/callback'
```

**成功响应（200）**：

```json
{
  "success": true,
  "message": "",
  "code": 200,
  "result": {
    "scope": "sso",
    "openid": "1878695833983819778",
    "access_token": "i7U_ygmPw_uX6RbyjuRKJmL4cBGERCBW36HA4K3boGY",
    "refresh_token": "yZUmHFvyTNjrfqk8J13-UTG24x0DbgJ73FPAyCti32U",
    "token_type": "Bearer",
    "expires_in": 7200,
    "refresh_expires_in": 14369,
    "client_id": "demo_client_b",
    "page_code": null
  },
  "timestamp": 1798544070183
}
```

**`result` 字段**

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `scope` | string | 授权范围：普通单点登录固定 `sso`；页面受控为 `page:<page_code>` |
| `openid` | string | 平台用户 ID（数字字符串），必须与 `/getUserInfoByOauth2` 的 `id` 一致 |
| `access_token` | string | 访问令牌，后续 `/checkAccessToken`、`/getUserInfoByOauth2`、`POST /logout` 使用 |
| `refresh_token` | string | 刷新令牌，只存客户端后端 |
| `token_type` | string | 固定 `Bearer` |
| `expires_in` | integer | `access_token` 有效秒数（默认 7200，且不会超过所属全局会话剩余时长） |
| `refresh_expires_in` | integer | `refresh_token` 剩余有效秒数（示例 14369，是**剩余值**，不是固定 14400） |
| `client_id` | string | 签发对象，必须等于本系统 `client_id`，否则按绑定异常拒绝 |
| `page_code` | string / null | 普通单点登录应为 `null`；页面受控应为当前页面编码 |

**失败响应**

| 场景 | HTTP | 响应示例 |
| --- | --- | --- |
| `client_id` 不存在/停用、或 `client_secret` 不匹配 | 401 | `{"success":false,"message":"客户端认证失败","code":401,"result":null,"timestamp":...}` |
| `grant_type` 不是 `authorization_code`/`refresh_token` | 400 | `{"success":false,"message":"不支持的 grant_type","code":400,"result":null,"timestamp":...}` |
| `code` 无效、过期、已兑换，`redirect_uri` 不一致，全局会话失效等 | 400 | `{"success":false,"message":"<协议返回的错误描述>","code":400,"result":null,"timestamp":...}` |

**注意**：`code` 一次性、60 秒有效；换到令牌 ≠ 当前一定可用，客户端回调里还应再调一次 `/checkAccessToken` 二次校验（校验全局会话是否仍活跃、权限是否有效）。

---

### 1.4 `POST /token` — 刷新令牌

| 项 | 内容 |
| --- | --- |
| 用途 | 用 `refresh_token` 换发一对新令牌 |
| 调用方 | 客户端后端 |
| 请求地址 | `http://192.9.230.21:19089/oauth2Server/oauth2/token` |
| Content-Type | `application/x-www-form-urlencoded` |

**Body 参数（form）**

| 参数 | 类型 | 必填 | 说明 | 示例 |
| --- | --- | --- | --- | --- |
| `grant_type` | string | 是 | 固定 `refresh_token` | `refresh_token` |
| `client_id` | string | 是 | 客户端编号 | `demo_client_b` |
| `client_secret` | string | 是 | 客户端密钥 | `DemoSecret2026!BatchTestKey888` |
| `refresh_token` | string | 是 | 上次 `/token` 返回的（未被使用过的）刷新令牌 | `yZUmHFvyTNjrfqk8J13-UTG24x0DbgJ73FPAyCti32U` |

**请求示例**：

```bash
curl --request POST 'http://192.9.230.21:19089/oauth2Server/oauth2/token' \
  --header 'Content-Type: application/x-www-form-urlencoded' \
  --data-urlencode 'grant_type=refresh_token' \
  --data-urlencode 'client_id=demo_client_b' \
  --data-urlencode 'client_secret=DemoSecret2026!BatchTestKey888' \
  --data-urlencode 'refresh_token=yZUmHFvyTNjrfqk8J13-UTG24x0DbgJ73FPAyCti32U'
```

**成功响应（200）**：结构与 1.3 完全一致（`scope`、`openid`、`access_token`、`refresh_token`、`token_type`、`expires_in`、`refresh_expires_in`、`client_id`、`page_code`），其中 `access_token` 与 `refresh_token` 都是**新值**，例如：`access_token=T4qxkd3PTjJW6NTg8lGBv3hRveYmr8vxkHVXoefE0Bc`、`refresh_token=eu6lMg7gPbnqzeFmmOoENfMmThfVP_IAuhhvHpOZ6t4`、`refresh_expires_in=14324`。

**失败响应**

| 场景 | HTTP | 响应示例 |
| --- | --- | --- |
| 客户端凭据错误 | 401 | `{"success":false,"message":"客户端认证失败","code":401,"result":null,"timestamp":...}` |
| 刷新令牌无效/已过期/已被使用、令牌族已撤销等 | 400 | `{"success":false,"message":"<错误原因>","code":400,"result":null,"timestamp":...}` |

**关键约束**：

- 刷新成功后 **旧 `access_token` 和旧 `refresh_token` 立即失效**，必须**成对原子替换**本地保存的令牌；
- **重放旧 `refresh_token` 会撤销整个 Token family**（同组授权全部作废），所以客户端要按会话串行刷新（示例用单飞锁），不要并发刷新；
- 刷新返回 `code=400` → 清本地令牌并重新授权；通信异常/绑定异常 → 也清除本地这组令牌，当前请求返回 503（失败关闭）。

---

### 1.5 `POST /checkAccessToken` — 实时校验令牌

| 项 | 内容 |
| --- | --- |
| 用途 | 判断某个 `access_token` 此刻是否仍有效（全局会话活跃、用户启用、权限/绑定仍有效） |
| 调用方 | 客户端后端（每次进入受保护页面/接口，以及回调换到令牌后） |
| 请求地址 | `http://192.9.230.21:19089/oauth2Server/oauth2/checkAccessToken` |
| Content-Type | `application/json` |

**Body 参数（JSON）**

| 字段 | 类型 | 必填 | 说明 | 示例 |
| --- | --- | --- | --- | --- |
| `clientId` | string | 是 | 客户端编号（也兼容 `client_id`） | `demo_client_b` |
| `clientSecret` | string | 是 | 客户端密钥（也兼容 `client_secret`） | `DemoSecret2026!BatchTestKey888` |
| `accessToken` | string | 是 | 待校验的访问令牌 | `6Ggav_6F3y4HwVKxqko5-9__suPvmhWMvd19vXqe7js` |
| `pageCode` | string | 否 | **页面受控模式必传**当前页面编码；普通单点登录**不要传**（也兼容 `page_code`） | `B_PAGE_01` |

**请求示例**：

```json
{
  "clientId": "demo_client_b",
  "clientSecret": "DemoSecret2026!BatchTestKey888",
  "accessToken": "6Ggav_6F3y4HwVKxqko5-9__suPvmhWMvd19vXqe7js"
}
```

**成功响应（200，令牌有效）**：

```json
{
  "success": true,
  "message": "",
  "code": 200,
  "result": {
    "active": true,
    "uid": "1878695833983819778",
    "client_id": "demo_client_b",
    "page_code": null,
    "expires_in": 7125
  },
  "timestamp": 1798544190123
}
```

**`result` 字段**

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `active` | boolean | 是否有效；`true` 才放行 |
| `uid` | string | 令牌持有的平台用户 ID，必须等于 `/token` 返回的 `openid`（以及 `/getUserInfoByOauth2` 的 `id`） |
| `client_id` | string | 必须等于本系统 `client_id` |
| `page_code` | string / null | 普通单点登录为 `null`；页面受控必须等于请求的 `pageCode` |
| `expires_in` | integer | 令牌剩余有效秒数（示例 7125） |

**失败响应**

| 场景 | HTTP | 响应示例 | 客户端处理 |
| --- | --- | --- | --- |
| 客户端凭据错误 | 401 | `{"success":false,"message":"客户端认证失败","code":401,"result":null,"timestamp":...}` | 配置问题，停止流程并查配置 |
| 令牌不存在/过期/已撤销、全局会话失效、用户被停用或权限被收回 | **200** | `{"success":false,"message":"Token无效或无页面权限","code":500,"result":{"active":false,"uid":null,"client_id":null,"page_code":null,"expires_in":0},"timestamp":...}` | 先尝试刷新一次；仍失败则清本地令牌重新授权 |
| 页面受控但请求未带 `pageCode` | 200 | `{"success":false,"message":"页面受控模式必须提供 page_code","code":500,"result":{"active":false,...}}` | 检查调用参数 |

**判定规则**（全部满足才算有效）：

1. 外壳 `success == true` 且 `code == 200`；
2. `result.active == true`；
3. `result.client_id` 等于本系统 `client_id`；
4. `result.uid` 等于本地这组令牌的持有人 `openid`；
5. 普通单点登录下 `result.page_code` 为 `null`（页面受控下须等于当前页面编码）。

**注意**：令牌无效时 HTTP 仍是 200，**必须看业务 `code` 和 `active`**，不能只看 HTTP 状态。平台不区分“不存在/过期/撤销/无权限”，统一按失效处理（先刷新，再重新授权）。

---

### 1.6 `POST /getUserInfoByOauth2` — 获取用户资料

| 项 | 内容 |
| --- | --- |
| 用途 | 用已校验的 `access_token` 取用户资料，用于建立本地会话/展示/绑定校验 |
| 调用方 | 客户端后端（固定回调内） |
| 请求地址 | `http://192.9.230.21:19089/oauth2Server/oauth2/getUserInfoByOauth2` |
| Content-Type | `application/x-www-form-urlencoded` |

**Body 参数（form）**

| 参数 | 类型 | 必填 | 说明 | 示例 |
| --- | --- | --- | --- | --- |
| `client_id` | string | 是 | 客户端编号 | `demo_client_b` |
| `client_secret` | string | 是 | 客户端密钥 | `DemoSecret2026!BatchTestKey888` |
| `tokenValue` | string | 是 | **字段名是 `tokenValue`（不是 `access_token`）**，值为已通过校验的访问令牌 | `LLwGdQbN3ZTBNiiBFWFn_EyTZOm38LTbV-Dl71AdfSY` |

**请求示例**：

```bash
curl --request POST 'http://192.9.230.21:19089/oauth2Server/oauth2/getUserInfoByOauth2' \
  --header 'Content-Type: application/x-www-form-urlencoded' \
  --data-urlencode 'client_id=demo_client_b' \
  --data-urlencode 'client_secret=DemoSecret2026!BatchTestKey888' \
  --data-urlencode 'tokenValue=LLwGdQbN3ZTBNiiBFWFn_EyTZOm38LTbV-Dl71AdfSY'
```

**成功响应（200）**：

```json
{
  "success": true,
  "message": "",
  "code": 200,
  "result": {
    "id": "1878695833983819778",
    "userCode": "sac",
    "name": "南自管理员",
    "companyCode": "A04A01",
    "enableStatus": 1
  },
  "timestamp": 1798544287333
}
```

**`result` 字段**

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | string | 平台用户 ID，必须等于 `/token` 的 `openid` |
| `userCode` | string | 用户编码（登录名），示例 `sac` |
| `name` | string | 用户姓名，示例 `南自管理员` |
| `companyCode` | string | 单位/机构编码，示例 `A04A01` |
| `enableStatus` | integer | 启用状态，`1` 为启用；非 `1` 客户端应拒绝建立会话 |
| `externalUserId` | string | **仅开启“外部账号必绑”时返回**，客户端本地用户编号（字符串）；本演示客户端 `externalAccountRequired=false`，不返回该字段 |

**失败响应**

| 场景 | HTTP | 响应示例 |
| --- | --- | --- |
| `client_id`/`client_secret` 错误 | 401 | `{"success":false,"message":"客户端认证失败","code":401,"result":null,"timestamp":...}` |
| `tokenValue` 无效/过期/全局会话失效/无权限 | 401 | `{"success":false,"message":"Token无效或页面权限已失效","code":401,"result":null,"timestamp":...}` |
| 用户不存在或已停用 | 401 | `{"success":false,"message":"用户不存在或已停用","code":401,"result":null,"timestamp":...}` |

**注意**：必须用表单提交且字段名为 `tokenValue`；请求 URL 只写接口路径，**不要带 `/authorize` 的 `response_type`、`redirect_uri`、`state` 等 query 参数**（否则重复的 `client_id` 可能与表单字段合并成 `demo_client_b,demo_client_b` 导致 401「客户端认证失败」）；也不需要门户的 `x-access-token` 头。

---

### 1.7 `POST /logout` — 撤销本客户端令牌（仅退出本系统）

| 项 | 内容 |
| --- | --- |
| 用途 | 客户端后端撤销 `accessToken` 所属的令牌族；**不动平台全局会话 `SSO_SID`** |
| 调用方 | 客户端后端（用户退出本系统时） |
| 请求地址 | `http://192.9.230.21:19089/oauth2Server/oauth2/logout` |
| Content-Type | `application/json` |

**Body 参数（JSON）**

| 字段 | 类型 | 必填 | 说明 | 示例 |
| --- | --- | --- | --- | --- |
| `clientId` | string | 是 | 客户端编号（兼容 `client_id`） | `demo_client_b` |
| `clientSecret` | string | 是 | 客户端密钥（兼容 `client_secret`） | `DemoSecret2026!BatchTestKey888` |
| `accessToken` | string | 是 | 要撤销的访问令牌 | `LLwGdQbN3ZTBNiiBFWFn_EyTZOm38LTbV-Dl71AdfSY` |

**请求示例**：

```json
{
  "clientId": "demo_client_b",
  "clientSecret": "DemoSecret2026!BatchTestKey888",
  "accessToken": "LLwGdQbN3ZTBNiiBFWFn_EyTZOm38LTbV-Dl71AdfSY"
}
```

**成功响应（200）**：

```json
{
  "success": true,
  "message": "",
  "code": 200,
  "result": {
    "revoked": true
  },
  "timestamp": 1798553569181
}
```

**`result` 字段**

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `revoked` | boolean | `true`：该 `accessToken` 当时有效并已撤销其令牌族；`false`：该令牌不存在/已失效/已被刷新替换（幂等，不报错） |

**失败响应**

| 场景 | HTTP | 响应示例 |
| --- | --- | --- |
| 客户端凭据错误 | 401 | `{"success":false,"message":"客户端认证失败","code":401,"result":null,"timestamp":...}` |

**注意**：

- 仅撤销令牌族，**不注销全局会话**：浏览器仍带 `SSO_SID` 时，再访问业务页面可免密重新授权进入本系统；
- 撤销后再调 `/checkAccessToken` 应返回 `code=500`；管理端查看客户端活跃状态 `active_count` 变 0；
- 若这枚令牌已因刷新轮换而失效，会返回 `revoked=false`（不是报错），属于正常幂等表现。

---

### 1.8 `GET /logout` — 全局单点退出

| 项 | 内容 |
| --- | --- |
| 用途 | 销毁平台全局会话、清除 `SSO_SID`、撤销该用户在该客户端全部令牌族，然后跳回客户端 |
| 调用方 | **浏览器顶层导航**（地址栏、`location.href`、`<a href>`、`<form>` 或客户端后端 302） |
| 请求地址 | `http://192.9.230.21:19089/oauth2Server/oauth2/logout` |
| 请求格式 | Query 参数；需要浏览器自动携带 `SSO_SID` Cookie（平台主机名下、`Path=/oauth2Server/oauth2`，无需也不能手动设置） |

**Query 参数**

| 参数 | 类型 | 必填 | 说明 | 示例 |
| --- | --- | --- | --- | --- |
| `client_id` | string | 是 | 客户端编号 | `demo_client_b` |
| `post_logout_redirect_uri` | string | 是 | 退出后的回跳地址，必须与登记的 `sysAddress` **协议、主机、端口严格一致**（路径可省略或为 `/`）；URL 编码后放入 Query | `http%3A%2F%2F192.9.230.21%3A18085%2F` |

**请求示例**（浏览器地址栏打开）：

```http
GET http://192.9.230.21:19089/oauth2Server/oauth2/logout?client_id=demo_client_b&post_logout_redirect_uri=http%3A%2F%2F192.9.230.21%3A18085%2F
```

（等价：`post_logout_redirect_uri=http://192.9.230.21:18085`，不要求末尾斜杠，但 scheme/host/port 必须与 `sysAddress` 一致。）

**成功响应（`302 Found`，无响应体）**：

```http
HTTP/1.1 302 Found
Location: http://192.9.230.21:18085/
Set-Cookie: SSO_SID=; Path=/oauth2Server/oauth2; Max-Age=0; HttpOnly; SameSite=Lax
```

若本次请求带了有效的 `SSO_SID`，SSO 服务端同时会：销毁 Redis 中的全局会话、撤销该用户在该客户端下的全部令牌族。随后浏览器再访问受保护页面或 `/authorize` 会跳转门户登录页要求重新输密码。

**失败响应**

| 场景 | HTTP | 说明 |
| --- | --- | --- |
| `client_id` 未登记/已停用 | 400 | Spring 错误响应，提示 `客户端未登记或已停用` |
| `post_logout_redirect_uri` 与登记 `sysAddress` 不同源或不合法 | 400 | Spring 错误响应，提示 `登出重定向地址未登记` |

**注意**：

- 必须让浏览器**顶层访问**：`window.location.href = logoutUrl`、`location.assign`、`<a href>`、`<form>` 或后端 302；**不能用 `router.push`**（只换前端路由、不发请求），**不能用 `fetch`/`axios`**（跨站 XHR 带不上 `SameSite=Lax` 的 `SSO_SID`，也不会换页）。
- 判断“全局退出是否真的生效”看三点：① 浏览器里 `SSO_SID` Cookie 被清除；② 再访问受保护页面或 `/authorize` 会跳门户登录页重新输密码；③ 原有 `access_token` 再调 `/checkAccessToken` 不再有效。若看 SSO 日志 `[SSO-ClientLogout] ... sub=<平台用户id>, revokedClientFamilies=...`：客户端全局退出会先调 `logoutSystem()` 用 `POST /logout` 撤销令牌族，再跳转 `GET /logout`，所以 `revokedClientFamilies=0` 也可能是**正常**的（令牌族已在前面被撤销）。只有 `sub=null` 才说明请求没带 `SSO_SID`（例如普通 curl 未用 Cookie Jar），此时只下发了清 Cookie 指令，**没有撤销任何全局会话**。
- 只退出本系统请用 1.7 的 `POST /logout`，不要用本接口（否则会把门户全局登录一起退掉）。

---

### 1.9 错误响应与处理原则（所有接口通用）

**响应形态速览**

| 接口 / 场景 | HTTP 状态 | 响应体 |
| --- | --- | --- |
| `/authorize` 客户端或回调非法 | 400 | `{"error":"...","error_description":"..."}`（不是统一外壳） |
| `/authorize` 其余拒绝 | 302 | 回跳 `redirect_uri?error=...&state=...` |
| `/token`、`/checkAccessToken`、`/getUserInfoByOauth2`、`POST /logout` 的客户端凭据错误 | 401 | 统一外壳，`success=false, code=401, message="客户端认证失败"` |
| `/token` 的授权码/刷新令牌错误 | 400 | 统一外壳，`success=false, code=400`，`message` 为错误原因 |
| `/checkAccessToken` 令牌无效/无权限 | 200 | 统一外壳，`success=false, code=500`，`result.active=false` |
| `/getUserInfoByOauth2` 令牌/用户问题 | 401 | 统一外壳，`code=401`，`message` 为对应原因 |
| `GET /logout` 参数/地址非法 | 400 | Spring 错误响应（非统一外壳） |

**客户端处理原则**

| 情况 | 处理 |
| --- | --- |
| HTTP 401 `客户端认证失败` | 核对 `client_id` / `client_secret`、请求格式（form 还是 JSON）、URL 是否误带重复 query 参数 |
| HTTP 400（一次性凭证/参数错误） | 不做无限重试；清理本地登录事务，重新发起授权 |
| `/checkAccessToken` 返回 `code=500` 或 `active=false` | 先尝试刷新一次；失败则清本地令牌并重新授权 |
| `/token` 刷新返回 `code=400` | 清除本地令牌，重新授权 |
| HTTP 5xx / 网络超时 | 停止当前业务请求，返回 503 或提示稍后重试；**不得放行，也不得当作“未登录”静默循环跳转** |
| 回调带 `error=access_denied` | 显示无权限，不循环跳 SSO |
| 日志 | 禁止记录 `client_secret`、`code`、Token、Cookie、完整回调查询串 |

**调用示例速查（Apifox 可直接粘贴的请求）**：更细的逐接口 curl、测试顺序与排障方法见 [SSO 接口 API 工具测试清单](../原理与参考/SSO接口API工具测试清单.md)。

---

## 第 2 部分：一步一步改造

下面 10 步就是“在你自己的业务系统里要做的改动”（其中**步骤 9“退出入口”是可选步骤**：不做也能完成接入，按产品需要决定是否实现）。每一步都包含：**目标 → 要做什么 → 示例代码 → 怎么算做对了**。

> **关于示例代码**：本文示例基于 Java 8、Spring Boot 2.7 编写，已按普通单点登录做了简化；示例仓库同时支持三种认证模式，因此部分方法参数、配置项与本文存在差异，接入以本文为准。代码块按用途标注如下：
>
> | 标签 | 含义 |
> | --- | --- |
> | **完整类** | 可以复制后调整包名直接使用 |
> | **核心方法** | 需要放入你指定的类，并结合自身项目结构集成 |
> | **业务示例** | 需要替换为接入方自己的实现 |
> | **可选功能** | 按产品需要决定是否实现 |

### 步骤 1：明确前提与账号识别方案

**目标**：动手前把边界定清楚，避免返工。

**要做什么**：

1. 向平台管理员申请客户端登记并确认（以现场 `192.9.230.21` 为例）。**接入方不需要自己操作平台管理端**，把下面这些告诉管理员即可：
   - 要登记的系统地址 `sysAddress`：浏览器实际访问你们的入口地址（如现场 `http://192.9.230.21:18085`，本机 `http://127.0.0.1:18085`）；
   - 回调路径 `callbackAddress`：固定填 `/api/auth/callback`（完整回调 = `sysAddress + /api/auth/callback`）；
   - 认证模式：普通单点登录 `SSO_ONLY`，`externalAccountRequired=false`（外部账号必绑关闭）；

   登记完成后管理员会一次性交付 `client_id`、`client_secret`（明文只在创建/重置时显示一次，立刻存进 `.env` 或配置中心，丢了只能请管理员重置）和一个测试账号。再确认：
   - 认证接口前缀：`http://192.9.230.21:19089/oauth2Server/oauth2`；门户登录页 URL 由管理员提供；
   - 平台侧已创建并启用客户端，模式为普通单点登录（`SSO_ONLY`），外部账号必绑关闭；
   - 已登记系统地址（如 `http://192.9.230.21:18085`）和固定回调路径 `/api/auth/callback`；
   - 已交付 `client_id`、`client_secret` 和至少一个测试账号（已有账号体系时，再准备一个未对应本地账号的对照用户）。
2. 核对四处地址完全一致：浏览器访问的系统地址、平台登记的系统地址、后端配置的完整回调、由前两者拼出的回调地址。
3. 二选一确定“客户端怎么认人”（两条路线登录流程完全一样）：
   - **方案 A：直接用平台用户编号**。平台返回 `id=9001`，本地就以 `9001` 识别用户并关联业务数据。适合新系统。
   - **方案 B：关联本地已有账号**。本地用户表加 `platform_user_id` 字段（唯一、稳定），登录后按平台编号查本地用户；查不到或已停用就拒绝建立本地会话，提示联系本系统管理员。**不要用姓名、手机号等会变化的字段匹配。**

**怎么算做对了**：能一句话说出“回调地址是什么、客户端编号是什么、用哪种账号方案”。

---

### 步骤 2：准备配置

**目标**：协议参数集中放在后端配置，密钥只留在服务端。

**要做什么**：协议参数集中在后端配置里，密钥只留在服务端。以 Spring Boot 为例分两层：

1. **环境变量 / `.env`（部署时填写，按环境变化）**。注释单独写一行——`.env` 按 Java properties 格式解析，写在值后面的 `# ...` 会被当成值的一部分：

```properties
# 平台认证接口前缀（以 /oauth2Server/oauth2 结尾，不是门户登录网页）
SSO_BASE_URL=http://192.9.230.21:19089/oauth2Server/oauth2
# 平台分配的客户端编号
SSO_CLIENT_ID=client_xxx
# 平台交付的明文密钥，仅后端可见
SSO_CLIENT_SECRET=替换为平台交付的密钥
# 固定回调完整地址，必须等于平台登记的系统地址 + /api/auth/callback
B_CALLBACK_URL=http://192.9.230.21:18085/api/auth/callback
```

2. **`application.yml`（加载 `.env`，并把环境变量映射成 `sso.*` 配置，随代码走）**：

```yaml
spring:
  config:
    # Spring Boot 默认不读 .env：声明从当前目录或上级目录加载（按 Java properties 解析）
    import: "optional:file:.env[.properties],optional:file:../.env[.properties]"

server:
  servlet:
    session:
      cookie:
        # HTTPS 部署时把 .env 的 COOKIE_SECURE 设为 true，本地会话 Cookie 才会带 Secure
        secure: ${COOKIE_SECURE:false}

sso:
  base-url: ${SSO_BASE_URL}
  client-id: ${SSO_CLIENT_ID}
  client-secret: ${SSO_CLIENT_SECRET}
  callback-url: ${B_CALLBACK_URL}
  connect-timeout: ${SSO_CONNECT_TIMEOUT:2s}
  read-timeout: ${SSO_READ_TIMEOUT:3s}
```

> **配置来源可以替换**：如果你们用配置中心、Kubernetes Secret 或 `application-*.yml`，把 4 个环境变量替换成对应的配置来源即可，`sso.*` 这层映射保持不变。`SSO_AUTH_MODE`、`SSO_REQUIRE_EXTERNAL_ACCOUNT` 是示例仓库同时演示三种模式才需要的开关，**接入普通单点登录不需要配置**。
>
> 可选运行项：`SERVER_PORT=18085`、`COOKIE_SECURE=false`（HTTPS 时设 `true`，由上面 `server.servlet.session.cookie.secure` 映射到本地会话 Cookie）。

**示例代码**（`config/SsoConfig.java`【完整类】，已按普通单点登录精简：只有协议前缀、客户端编号/密钥、回调地址和超时，没有模式开关、页面编码或外部账号字段；可复制后改包名使用）：
```java
package com.dcs4.ssoclient.config;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 从 application.yml / 环境变量读取 SSO 参数；client_secret 只留在后端。 */
@Component
public class SsoConfig {
  @Value("${sso.base-url}")
  private String baseUrl;

  @Value("${sso.client-id}")
  private String clientId;

  @Value("${sso.client-secret:}")
  private String clientSecret;

  @Value("${sso.callback-url}")
  private String callbackUrl;

  @Value("${sso.connect-timeout:2s}")
  private Duration connectTimeout;

  @Value("${sso.read-timeout:3s}")
  private Duration readTimeout;

  /** SSO 公共协议前缀；不是门户网页地址，也不是内部 /internal/sso 地址。 */
  public String endpoint(String path) {
    String value = require(baseUrl, "SSO_BASE_URL");
    if (value.endsWith("/")) {
      value = value.substring(0, value.length() - 1);
    }
    return value + path;
  }

  /** 调后端协议接口前，确认客户端编号、密钥、回调地址都已配置。 */
  public void requireBackendCredentials() {
    require(clientId, "SSO_CLIENT_ID");
    require(clientSecret, "SSO_CLIENT_SECRET");
    require(callbackUrl, "B_CALLBACK_URL");
  }

  public String getClientId() {
    return clientId;
  }

  public String getClientSecret() {
    return clientSecret;
  }

  public String getCallbackUrl() {
    return callbackUrl;
  }

  public Duration getConnectTimeout() {
    return connectTimeout;
  }

  public Duration getReadTimeout() {
    return readTimeout;
  }

  private String require(String value, String environmentName) {
    if (!StringUtils.hasText(value)) {
      throw new IllegalStateException("请配置 " + environmentName);
    }
    return value.trim();
  }
}
```

**怎么算做对了**：应用能启动且配置校验通过（缺任一项时，调用 SSO 前会明确提示“请配置 …”）；`application.yml` 里能看到 `sso.*` 与 4 个环境变量的对应关系；代码仓库和前端构建产物里搜不到 `client_secret`。

---

### 步骤 3：封装 SSO 客户端（唯一出口）

**目标**：所有对平台的 HTTP 调用集中在一个类里，业务代码不自己拼 URL、不解析裸 JSON；统一区分“平台不可用”和“业务失败”。

**要做什么**：封装 7 个方法，和第一部分接口一一对应；统一处理 `{code, success, message, result}` 外壳和网络异常，超时时间取步骤 2 的配置。

**示例代码**（`sso/SsoGateway.java`【完整接口】，业务代码只依赖它，不关心 HTTP 细节）：

```java
package com.dcs4.ssoclient.sso;

import com.dcs4.ssoclient.sso.SsoModels.ActiveTokenData;
import com.dcs4.ssoclient.sso.SsoModels.TokenData;
import com.dcs4.ssoclient.sso.SsoModels.UserInfo;

/** 业务代码只依赖这个接口：协议字段、HTTP 细节和异常分类都留在 SsoClient 里。 */
public interface SsoGateway {
  String authorizeUrl(String state);

  TokenData exchangeCode(String code);

  TokenData refresh(String refreshToken);

  ActiveTokenData checkAccessToken(String accessToken);

  UserInfo getUserInfo(String accessToken);

  boolean logout(String accessToken);

  String globalLogoutUrl(String postLogoutRedirectUri);

  /** 协议拒绝（unavailable=false）与 SSO 不可达（unavailable=true）必须分开处理。 */
  class SsoClientException extends RuntimeException {
    private final boolean unavailable;

    public SsoClientException(String message, boolean unavailable) {
      super(message);
      this.unavailable = unavailable;
    }

    public SsoClientException(String message, boolean unavailable, Throwable cause) {
      super(message, cause);
      this.unavailable = unavailable;
    }

    public boolean isUnavailable() {
      return unavailable;
    }
  }
}
```

**示例代码**（`sso/SsoClient.java`【完整类】，已精简：`authorizeUrl(state)`、`checkAccessToken(token)` 都不带页面参数；响应模型见 `sso/SsoModels.java`，完整精简代码见附录 D）：

```java
package com.dcs4.ssoclient.sso;

import com.dcs4.ssoclient.config.SsoConfig;
import com.dcs4.ssoclient.sso.SsoGateway.SsoClientException;
import com.dcs4.ssoclient.sso.SsoModels.ActiveTokenData;
import com.dcs4.ssoclient.sso.SsoModels.ApiEnvelope;
import com.dcs4.ssoclient.sso.SsoModels.LogoutData;
import com.dcs4.ssoclient.sso.SsoModels.TokenData;
import com.dcs4.ssoclient.sso.SsoModels.UserInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * 普通单点登录下对远端 SSO 的 HTTP 封装：地址拼接、表单/JSON 字段、错误分类都在这里。
 * 业务代码只依赖 SsoGateway，不自己拼 URL、不解析裸 JSON。
 */
@Service
public class SsoClient implements SsoGateway {
  private final SsoConfig config;
  private final ObjectMapper json;
  private final RestTemplate http;

  public SsoClient(SsoConfig config, ObjectMapper json, RestTemplateBuilder builder) {
    this.config = config;
    this.json = json;
    this.http = builder
        .setConnectTimeout(config.getConnectTimeout())
        .setReadTimeout(config.getReadTimeout())
        .build();
  }

  /** 【授权入口】只生成地址：固定回调、state 由后端决定，URL 里绝不出现密钥。 */
  @Override
  public String authorizeUrl(String state) {
    config.requireBackendCredentials();
    return UriComponentsBuilder.fromHttpUrl(config.endpoint("/authorize"))
        .queryParam("response_type", "code")
        .queryParam("client_id", config.getClientId())
        .queryParam("redirect_uri", config.getCallbackUrl())
        .queryParam("state", state)
        .build().encode().toUriString();
  }

  /** 【固定回调】一次性 code 只在后端兑换；redirect_uri 必须与授权时、平台登记完全一致。 */
  @Override
  public TokenData exchangeCode(String code) {
    MultiValueMap<String, String> form = baseTokenForm("authorization_code");
    form.add("code", code);
    form.add("redirect_uri", config.getCallbackUrl());
    return requireData(postForm("/token", form), TokenData.class, "SSO 未返回 Token");
  }

  /** 【续期】refresh_token 只能消费一次；调用方负责串行刷新和成对替换。 */
  @Override
  public TokenData refresh(String refreshToken) {
    MultiValueMap<String, String> form = baseTokenForm("refresh_token");
    form.add("refresh_token", refreshToken);
    return requireData(postForm("/token", form), TokenData.class, "SSO 未返回刷新 Token");
  }

  /** 【每次进入页面】实时校验令牌；业务外壳 success 与 result.active 必须同时有效。 */
  @Override
  public ActiveTokenData checkAccessToken(String accessToken) {
    Map<String, String> body = new LinkedHashMap<String, String>();
    body.put("clientId", config.getClientId());
    body.put("clientSecret", config.getClientSecret());
    body.put("accessToken", accessToken);

    ApiEnvelope envelope = postJson("/checkAccessToken", body);
    // 业务 code=500 表示“令牌无效”，不是网络异常：按 active=false 返回，由调用方去刷新
    if (!envelope.isSuccess() || envelope.getCode() != 200) {
      if (envelope.getCode() == 500) {
        return new ActiveTokenData();
      }
      throw new SsoClientException("SSO Token 校验失败", false);
    }
    JsonNode data = envelope.getResult();
    if (data == null || data.isNull()) {
      return new ActiveTokenData();
    }
    try {
      return json.treeToValue(data, ActiveTokenData.class);
    } catch (Exception e) {
      throw new SsoClientException("SSO Token 校验响应格式错误", false, e);
    }
  }

  /** 【固定回调】用已校验的令牌取用户资料；不信任浏览器自报身份。 */
  @Override
  public UserInfo getUserInfo(String accessToken) {
    MultiValueMap<String, String> form = new LinkedMultiValueMap<String, String>();
    form.add("client_id", config.getClientId());
    form.add("client_secret", config.getClientSecret());
    form.add("tokenValue", accessToken);          // 字段名是 tokenValue，不是 access_token
    return requireData(postForm("/getUserInfoByOauth2", form), UserInfo.class, "SSO 未返回用户信息");
  }

  /** 【仅退出本系统】撤销当前令牌所属的令牌族，不动平台全局会话 SSO_SID。 */
  @Override
  public boolean logout(String accessToken) {
    Map<String, String> body = new LinkedHashMap<String, String>();
    body.put("clientId", config.getClientId());
    body.put("clientSecret", config.getClientSecret());
    body.put("accessToken", accessToken);
    LogoutData data = requireData(postJson("/logout", body), LogoutData.class, "SSO 未返回注销结果");
    return data.isRevoked();
  }

  /** 【全局退出】只生成 GET /logout 地址，由浏览器顶层跳转；后端不直接访问它。 */
  @Override
  public String globalLogoutUrl(String postLogoutRedirectUri) {
    config.requireBackendCredentials();
    return UriComponentsBuilder.fromHttpUrl(config.endpoint("/logout"))
        .queryParam("client_id", config.getClientId())
        .queryParam("post_logout_redirect_uri", postLogoutRedirectUri)
        .build().encode().toUriString();
  }

  private MultiValueMap<String, String> baseTokenForm(String grantType) {
    config.requireBackendCredentials();
    MultiValueMap<String, String> form = new LinkedMultiValueMap<String, String>();
    form.add("grant_type", grantType);
    form.add("client_id", config.getClientId());
    form.add("client_secret", config.getClientSecret());
    return form;
  }

  private ApiEnvelope postForm(String endpoint, MultiValueMap<String, String> form) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
    return exchange(endpoint, new HttpEntity<MultiValueMap<String, String>>(form, headers));
  }

  private ApiEnvelope postJson(String endpoint, Map<String, String> body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    return exchange(endpoint, new HttpEntity<Map<String, String>>(body, headers));
  }

  /** 【错误边界】网络不可用与业务失败分开：不可用标记 unavailable，调用方必须失败关闭。 */
  private ApiEnvelope exchange(String endpoint, HttpEntity<?> entity) {
    try {
      ResponseEntity<String> response =
          http.exchange(URI.create(config.endpoint(endpoint)), HttpMethod.POST, entity, String.class);
      ApiEnvelope envelope = json.readValue(response.getBody(), ApiEnvelope.class);
      if (envelope == null) {
        throw new SsoClientException("SSO 返回空响应", false);
      }
      return envelope;
    } catch (RestClientResponseException e) {
      // HTTP 4xx/5xx：5xx 视为不可用；4xx 取响应里的 message 或 error_description
      boolean unavailable = e.getRawStatusCode() >= 500;
      String message = unavailable ? "SSO 服务暂不可用" : responseMessage(e.getResponseBodyAsString());
      throw new SsoClientException(message, unavailable, e);
    } catch (ResourceAccessException e) {
      // 连不上、超时
      throw new SsoClientException("无法连接 SSO 服务", true, e);
    } catch (SsoClientException e) {
      throw e;
    } catch (Exception e) {
      throw new SsoClientException("无法解析 SSO 响应", false, e);
    }
  }

  /** 统一判定：success=true 且 code=200 才算业务成功，再取 result 转成目标类型。 */
  private <T> T requireData(ApiEnvelope envelope, Class<T> type, String emptyMessage) {
    if (!envelope.isSuccess() || envelope.getCode() != 200) {
      String message = StringUtils.hasText(envelope.getMessage()) ? envelope.getMessage() : "SSO 请求失败";
      throw new SsoClientException(message, false);
    }
    JsonNode data = envelope.getResult();
    if (data == null || data.isNull()) {
      throw new SsoClientException(emptyMessage, false);
    }
    try {
      return json.treeToValue(data, type);
    } catch (Exception e) {
      throw new SsoClientException("SSO 响应字段不完整", false, e);
    }
  }

  private String responseMessage(String body) {
    try {
      ApiEnvelope envelope = json.readValue(body, ApiEnvelope.class);
      if (envelope != null && StringUtils.hasText(envelope.getMessage())) {
        return envelope.getMessage();
      }
      JsonNode node = json.readTree(body);
      if (node != null && node.hasNonNull("error_description")) {
        return node.get("error_description").asText();
      }
    } catch (Exception ignored) {
      // 不把可能含协议数据的原始响应写进日志
    }
    return "SSO 拒绝请求";
  }
}
```

**怎么算做对了**：用 mock 验证两件事——`code=500` 被识别为“令牌无效”而不是抛异常；请求超时被标记为“不可用”。

---

### 步骤 4：实现登录事务存储（state）

**目标**：`state` 和当前浏览器会话绑定、只能用一次，并记住用户原本要去的页面。

**要做什么**：在服务端会话（或 Redis）中维护 `state -> {目标路径, 创建时间, 过期时间}`。TTL 10 分钟、单会话最多 16 条，生成时顺手清理过期记录，回调消费时**先删除再返回**。目标路径只能取服务端保存的值，**不能**从回调 query 参数里取（否则会被利用做开放重定向）。

**示例代码**（`auth/LoginStateStore.java`【完整类】，已精简：每个登录事务只记目标路径，不含页面编码）：

```java
package com.dcs4.ssoclient.auth;

import java.io.Serializable;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

/**
 * 保存一次性 state 及其原目标路径。同一会话用 Map 保存多个登录事务，支持多标签页。
 * 回调时先删除再使用；过期事务在下次读写时顺手清理。
 *
 * <p>并发说明：事务表的读写都在这张表对象上加短锁（只有内存操作，不含网络调用）；
 * 用 LinkedHashMap 记录插入顺序，超过上限时直接淘汰最早创建的事务。
 */
@Component
public class LoginStateStore {
  private static final String ATTRIBUTE = LoginStateStore.class.getName() + ".transactions";
  private static final long TTL_MILLIS = 10L * 60L * 1000L;
  private static final int MAX_PENDING = 16;
  /** 只用于“首次建表”的固定锁：不锁 HttpSession 对象（原因见 SessionLocks 说明）。 */
  private static final Object CREATION_LOCK = new Object();
  private final SecureRandom random = new SecureRandom();

  /** 进入未授权页面时创建 state，绑定本次要回到的目标路径。 */
  public String begin(HttpSession session, String targetPath) {
    Map<String, LoginTransaction> values = getOrCreateTransactions(session);
    synchronized (values) {
      // 1. 清理过期记录
      removeExpired(values);
      // 2. 超过上限时淘汰最早创建的一条（LinkedHashMap 按插入顺序迭代）
      while (values.size() >= MAX_PENDING) {
        Iterator<String> oldest = values.keySet().iterator();
        if (!oldest.hasNext()) {
          break;
        }
        oldest.next();
        oldest.remove();
      }
      // 3. 生成随机 state，记下目标路径和过期时间
      String state = randomState();
      long startedAtMillis = System.currentTimeMillis();
      values.put(state, new LoginTransaction(targetPath, startedAtMillis, startedAtMillis + TTL_MILLIS));
      return state;
    }
  }

  /** 先删除后返回；即使后续 code 兑换失败，这个 state 也不能再用第二次。 */
  public LoginTransaction consume(HttpSession session, String state) {
    if (session == null || state == null) {
      return null;
    }
    Map<String, LoginTransaction> values = findTransactions(session);
    if (values == null) {
      return null;
    }
    synchronized (values) {
      removeExpired(values);
      return values.remove(state);
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, LoginTransaction> findTransactions(HttpSession session) {
    Object raw = session.getAttribute(ATTRIBUTE);
    return raw instanceof Map ? (Map<String, LoginTransaction>) raw : null;
  }

  /** 惰性建表：用固定锁做双重检查，避免每次请求都去锁 session 对象。 */
  private Map<String, LoginTransaction> getOrCreateTransactions(HttpSession session) {
    Map<String, LoginTransaction> values = findTransactions(session);
    if (values != null) {
      return values;
    }
    synchronized (CREATION_LOCK) {
      values = findTransactions(session);
      if (values == null) {
        values = new LinkedHashMap<String, LoginTransaction>();
        session.setAttribute(ATTRIBUTE, values);
      }
      return values;
    }
  }

  /** 调用方必须已经持有 values 的锁。 */
  private void removeExpired(Map<String, LoginTransaction> values) {
    long now = System.currentTimeMillis();
    Iterator<Map.Entry<String, LoginTransaction>> iterator = values.entrySet().iterator();
    while (iterator.hasNext()) {
      if (iterator.next().getValue().getExpiresAt() <= now) {
        iterator.remove();
      }
    }
  }

  private String randomState() {
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  public static final class LoginTransaction implements Serializable {
    private static final long serialVersionUID = 1L;
    private final String targetPath;
    private final long startedAtMillis;
    private final long expiresAt;

    private LoginTransaction(String targetPath, long startedAtMillis, long expiresAt) {
      this.targetPath = targetPath;
      this.startedAtMillis = startedAtMillis;
      this.expiresAt = expiresAt;
    }

    public String getTargetPath() {
      return targetPath;
    }

    public long getStartedAtMillis() {
      return startedAtMillis;
    }

    public long getExpiresAt() {
      return expiresAt;
    }
  }
}
```

**怎么算做对了**：同一个 `state` 用第二次回调返回 400；过期 `state` 返回 400；多个标签页同时登录互不影响。

---

### 步骤 5：在后端入口加“登录守卫”

**目标**：所有受保护页面和数据接口都经过后端校验；前端隐藏菜单不算权限控制。已有令牌也要实时向平台校验，通过后再执行本系统自己的角色/数据权限。

**要做什么**：在页面 Controller、拦截器或 Filter 里统一调用同一个守卫方法。页面入口校验不通过就 302 整页跳登录；数据接口（JSON）则返回 401，把平台授权地址放进响应体 `loginUrl` 交给前端整页跳转。

守卫需要三个辅助组件：**会话锁** `SessionLocks`（每个会话一把，存成会话属性）、**令牌存储** `TokenStore`（普通单点登录全系统一组令牌，直接存成一个会话属性）、**登录事务** `LoginStateStore`（步骤 4 已实现）。

**前端前提（必须，通常无需改代码）**：受保护页面必须由浏览器**整页导航**进入——点 `<a href>`、地址栏输入、表单提交或后端 302。如果前端是纯 SPA 且用 `router.push('/login')` 画自己的登录页，浏览器不会访问后端守卫，也就无从 302 到平台 `/authorize`：这种情况要么在前端加一次整页跳转（`window.location.assign(loginUrl)`），要么由 SSO 增加后端代办登录（见第 0 部分）。**发起登录（到平台 `/authorize`）和全局退出一样，只能整页导航，不能用 XHR/fetch。**

**为什么必须每次校验（管控边界，别省这一步）**：SSO 无法强制客户端来问，只能由客户端守卫主动调 `/checkAccessToken`。不调用校验、且本地会话设得很长的客户端，只在首次登录时借用了 SSO，之后平台的管理端强退、停用用户、全局退出都不起作用——等于接入失败。令牌有效期（`access_token` 2h、refresh 不超过全局会话、全局会话空闲 30m/绝对 4h）只是兜底，替代不了每次校验。若觉得每次远程调用太重：把校验收口到这一个守卫，或对纯读接口用 5–30 秒的短缓存（只缓存正向匹配、键含 `accessToken`、不缓存通信异常，退出/换用户时清掉），写操作仍实时校验；验收时用管理端撤销令牌后下一次请求必须被拒绝来验证。详见 [SSO 原理与凭证模型](../原理与参考/SSO原理与凭证模型.md) 第三节“管控边界”。

**示例代码**（页面入口 `demo/PageController.java`【业务示例】，已精简：普通单点登录不需要页面目录，路径直接作为目标路径传给守卫；`PageView.render(path, user)` 是示例的 HTML 渲染，换成你们自己的页面即可）：

```java
package com.dcs4.ssoclient.demo;

import com.dcs4.ssoclient.auth.PageAccessService;
import com.dcs4.ssoclient.auth.PageAccessService.AccessResult;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** 受保护页面的入口：先过统一守卫，通过后才渲染页面。 */
@Controller
public class PageController {
  private final PageAccessService access;

  public PageController(PageAccessService access) {
    this.access = access;
  }

  @GetMapping({"/pages/orders", "/pages/reports", "/pages/operations"})
  public ResponseEntity<String> page(HttpServletRequest request) {
    // 1. 真实请求路径：既是页面地址，也是登录成功后要回到的目标
    String path = request.getRequestURI().substring(request.getContextPath().length());
    // 2. 统一守卫：没有有效令牌时，302 让浏览器整页去 SSO 授权
    AccessResult decision = access.enter(request, path);
    if (!decision.isAllowed()) {
      return ResponseEntity.status(HttpStatus.FOUND).location(decision.getRedirect()).build();
    }
    // 3. 校验通过才渲染页面，并禁止浏览器缓存
    String html = PageView.render(path, decision.getUser());
    return ResponseEntity.ok()
        .contentType(MediaType.TEXT_HTML)
        .cacheControl(CacheControl.noStore())
        .header(HttpHeaders.PRAGMA, "no-cache")
        .body(html);
  }
}
```

**示例代码**（会话锁 `auth/SessionLocks.java`【完整类】：每个会话一把锁，锁存成会话属性——回调执行 `changeSessionId()` 之后仍是同一把，会话销毁后随属性回收）：

```java
package com.dcs4.ssoclient.auth;

import java.util.concurrent.locks.ReentrantLock;
import javax.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

/**
 * 每个会话一把互斥锁：只用于刷新、写令牌/身份、退出清理这类临界区，不包住每次请求的校验。
 * 锁存在会话属性里：changeSessionId() 之后仍是同一把；会话销毁后随属性一起回收。
 */
@Component
public class SessionLocks {
  private static final String LOCK_ATTRIBUTE = SessionLocks.class.getName() + ".lock";
  private static final Object CREATION_LOCK = new Object();

  public ReentrantLock getLock(HttpSession session) {
    Object existing = session.getAttribute(LOCK_ATTRIBUTE);
    if (existing instanceof ReentrantLock) {
      return (ReentrantLock) existing;
    }
    synchronized (CREATION_LOCK) {
      existing = session.getAttribute(LOCK_ATTRIBUTE);
      if (existing instanceof ReentrantLock) {
        return (ReentrantLock) existing;
      }
      ReentrantLock lock = new ReentrantLock();
      session.setAttribute(LOCK_ATTRIBUTE, lock);
      return lock;
    }
  }
}
```

**示例代码**（令牌存储 `auth/TokenStore.java`【完整类】。普通单点登录和外部账号绑定全系统只有一组令牌，直接存成一个会话属性即可；页面受控模式才需要 `Map<pageCode, StoredToken>`）：

```java
package com.dcs4.ssoclient.auth;

import com.dcs4.ssoclient.sso.SsoModels.StoredToken;
import javax.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

/** 全系统一组令牌：整组读写，刷新时成对替换，不分别覆盖 accessToken / refreshToken。 */
@Component
public class TokenStore {
  private static final String ATTRIBUTE = TokenStore.class.getName() + ".token";

  public StoredToken get(HttpSession session) {
    Object value = session.getAttribute(ATTRIBUTE);
    return value instanceof StoredToken ? (StoredToken) value : null;
  }

  /** 整组写入（新令牌对或刷新后的替换值）。 */
  public void save(HttpSession session, StoredToken token) {
    session.setAttribute(ATTRIBUTE, token);
  }

  /** 清空并返回被清掉的令牌；退出时用它拿要撤销的 accessToken。 */
  public StoredToken clear(HttpSession session) {
    Object value = session.getAttribute(ATTRIBUTE);
    session.removeAttribute(ATTRIBUTE);
    return value instanceof StoredToken ? (StoredToken) value : null;
  }
}
```

守卫逻辑在 `auth/PageAccessService.java` 的 `enter()`（【核心方法】。数据接口未登录时返回 401 + `loginUrl` 的写法：`return ResponseEntity.status(401).body(Collections.singletonMap("loginUrl", decision.getRedirect().toString()));`）：

```java
private static final String USER_ATTRIBUTE = PageAccessService.class.getName() + ".user";

/** 每次真实页面请求都从后端进入；只检查前端菜单不能防止直接 URL 越权。 */
public AccessResult enter(HttpServletRequest request, String path) {
  HttpSession session = request.getSession(true);
  try {
    StoredToken current = tokens.get(session);
    if (current != null) {
      // 本次请求开始时的身份快照：用于发现“校验期间换了账号”
      UserInfo userAtStart = currentUser(session);
      // 1. 快路径（不加锁）：实时向 SSO 校验令牌
      ActiveTokenData checked = checkOrFailClosed(current.getAccessToken());
      // 2. 校验通过后、放行前，短暂拿锁核对“令牌与身份仍是本次校验的那一份”：
      //    校验期间可能发生了页面退出、令牌刷新或换账号，那些情况下这一请求不能继续放行
      if (matches(checked, current)
          && userMatchesToken(userAtStart, current)
          && stillCurrent(session, current, userAtStart)) {
        return AccessResult.allowed(userAtStart);
      }
      // 3. 慢路径（按会话串行）：刷新一次，或重读并发换号后的最新状态
      StoredToken refreshed = refreshSingleFlight(session, current, userAtStart);
      // 刷新成功也要做同样的放行前复核：释放刷新锁之后，用户仍可能刚好退出了当前页面或换了账号
      if (refreshed != null && stillCurrent(session, refreshed, userAtStart)) {
        return AccessResult.allowed(userAtStart);
      }
    }
  } catch (IllegalStateException invalidated) {
    // 并发退出把会话销毁了：按未登录处理，重建会话后重新授权
    session = request.getSession(true);
  }

  // 4. 没有可用令牌：保存目标路径并生成 state（会话刚被销毁时换新会话重试一次）
  String state = beginLogin(request, session, path);
  return AccessResult.redirect(URI.create(sso.authorizeUrl(state)));
}

/** 放行前的最后一次内存核对：只做判断、不调用 SSO，拿锁时间极短。 */
private boolean stillCurrent(HttpSession session, StoredToken validated, UserInfo userAtStart) {
  ReentrantLock lock;
  try {
    lock = sessionLocks.getLock(session);
  } catch (IllegalStateException invalidated) {
    return false;
  }
  lock.lock();
  try {
    // 令牌必须还是刚才校验的那一份：被退出删除或被刷新/换号替换都不放行
    if (tokens.get(session) != validated) {
      return false;
    }
    UserInfo now = currentUser(session);
    return userMatchesToken(now, validated)
        && Objects.equals(userId(userAtStart), userId(now));
  } catch (IllegalStateException invalidated) {
    return false;
  } finally {
    lock.unlock();
  }
}

/** 保存登录事务：会话可能刚被并发退出销毁，换新会话重试一次，仍失败返回 503。 */
private String beginLogin(HttpServletRequest request, HttpSession session, String path) {
  try {
    return states.begin(session, path);
  } catch (IllegalStateException invalidated) {
    HttpSession fresh = request.getSession(true);
    try {
      return states.begin(fresh, path);
    } catch (IllegalStateException again) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "登录会话已失效，请重新打开页面");
    }
  }
}

/** 会话里的当前用户必须与令牌持有人（openid）一致，避免并发切换账号时把两者拼在一起放行。 */
private boolean userMatchesToken(UserInfo user, StoredToken token) {
  return user != null && token != null && user.getId() != null
      && user.getId().equals(token.getSubject());
}

private String userId(UserInfo user) {
  return user == null ? null : user.getId();
}
```

**并发要点（记住四句话就够）**：

1. **正常校验可以并发**：`checkAccessToken` 是同步 HTTP 调用（示例连接 2s、读取 3s），快路径不拿锁，同一会话的多个请求并行校验、不排队。
2. **同一会话的刷新只允许一个请求执行**：慢路径按会话加锁（单飞），拿到锁先重读令牌，别人已刷新就复用；一次性 `refresh_token` 被两个线程同时提交，会导致令牌族被撤销。
3. **修改会话身份、保存令牌、退出时使用同一把锁**：回调写会话、退出清令牌、刷新写回都拿这把锁；快路径在校验通过后也短暂拿锁核对一次（`stillCurrent`），确认令牌没有被退出、刷新或换号替换再放行。
4. **网络请求尽量放在锁外，刷新整套操作除外**：刷新锁内包含 `/token` 与新令牌校验两次调用（单飞必需）；远端注销等网络动作放在锁外。

配套说明：

- **锁保存在会话属性里**（`SessionLocks.getLock(session)`），一个会话一把：回调执行 `changeSessionId()` 之后仍是同一把锁。不要按 `sessionId` 哈希分段（换号后会取到另一把锁，两个线程可能同时拿同一个 `refresh_token` 去刷新），也不要 `synchronized(session)`（换成 Spring Session 等实现时每次请求可能是不同的包装对象，锁会失效）。
- **请求执行期间换了账号**：慢路径发现“最新令牌的持有人与本次请求开始时不同”时直接返回 null，终止原请求、不清新账号刚建立的授权；快路径的 `stillCurrent` 也会拒绝这类请求。
- **并发退出**会把会话销毁：`IllegalStateException` 一律按“未登录 / 退出中”处理（重新授权或返回 0），不要变成 500；`logoutSystem` 在锁内完成“取令牌 → 清空 → 销毁会话”，再在锁外调远端注销，避免注销期间被并发刷新写回新令牌却没人撤销。
- **多实例部署**时这把进程内锁要换成分布式锁，会话与令牌要放到共享存储（如 Redis）。

**怎么算做对了**：直接访问受保护 URL 被 302 到平台登录页；用伪造/过期令牌访问被拒绝；平台不可达时返回 503，既不放行也不死循环跳转。

---

### 步骤 6：实现固定回调入口

**目标**：一个回调地址处理所有登录结果，任何页面都不重复写协议代码。

**要做什么**：注册 `GET /api/auth/callback`，严格按下面的顺序处理；任何一步失败都终止本次登录并给出明确错误，不自动重跳。

**前端注意**：`/api/auth/callback` 必须由后端直接处理，不能被 SPA 前端路由或前端鉴权守卫拦截（history 模式路由要排除该路径），否则浏览器到不了后端回调，一次性 `state` 还会被白白消耗。

**示例代码**（回调入口 `backend/src/main/java/com/dcs4/ssoclient/auth/AuthController.java` 的 `callback()`）：

```java
/** 所有页面共用的固定后端回调。 */
@GetMapping("/api/auth/callback")
public ResponseEntity<Void> callback(
    @RequestParam(name = "code", required = false) String code,
    @RequestParam(name = "state", required = false) String state,
    @RequestParam(name = "error", required = false) String error,
    HttpServletRequest request) {
  log.debug("[AuthController] 收到 SSO 固定回调: hasCode={}, hasState={}, error={}",
      code != null, state != null, error);
  // 1. 完成一次性事务和 Token 处理，取回服务端登记的目标。
  URI target = access.completeCallback(request, code, state, error);
  log.info("[AuthController] 回调处理完毕，303 重定向到业务页面: {}", target);
  // 2. 浏览器重新请求业务页面，继续经过页面守卫。
  return ResponseEntity.status(HttpStatus.SEE_OTHER).location(target).build();
}
```

回调主流程 `auth/PageAccessService.java` 的 `completeCallback()`（连同下面三个校验辅助方法）：

```java
/**
 * 固定回调主流程：消费 state → 换令牌 → 二次校验 → 取用户 → 写会话 → 303 回原页面。
 * 同一个 client_id 所有页面共用这一个回调，不要为每个页面重复写协议代码。
 */
public URI completeCallback(
    HttpServletRequest request, String code, String state, String protocolError) {
  HttpSession session = request.getSession(false);
  // 1. 先消费一次性 state，取回原目标路径；读的时候会话已被并发退出销毁 → 400
  LoginTransaction transaction;
  try {
    transaction = states.consume(session, state);
  } catch (IllegalStateException invalidated) {
    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "登录会话已失效，请从业务入口重试");
  }
  if (transaction == null) {
    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "登录事务不存在、过期或已使用");
  }
  // 2. SSO 拒绝或缺少 code：终止本次登录，不在这里自动重新发起
  if (StringUtils.hasText(protocolError)) {
    HttpStatus status = "access_denied".equals(protocolError) ? HttpStatus.FORBIDDEN : HttpStatus.BAD_REQUEST;
    throw new ResponseStatusException(status, "SSO 拒绝本次页面授权：" + protocolError);
  }
  if (!StringUtils.hasText(code)) {
    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SSO 未返回授权码");
  }

  try {
    // 3. 后端用 code 换令牌，核对令牌属于本系统且 page_code 为空
    TokenData issued = sso.exchangeCode(code);
    validateIssuedToken(issued);
    // 4. 再实时校验一次新令牌：兑换成功不等于此刻可以放行
    ActiveTokenData checked = sso.checkAccessToken(issued.getAccessToken());
    StoredToken stored = new StoredToken(issued, nowSeconds());
    if (!matches(checked, stored)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token 校验未通过");
    }
    // 5. 取用户资料：user.id 必须等于 openid，且用户处于启用状态
    UserInfo user = sso.getUserInfo(issued.getAccessToken());
    if (user == null || !issued.getOpenid().equals(user.getId())
        || !Integer.valueOf(1).equals(user.getEnableStatus())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "用户信息无效或用户已停用");
    }
    // 6/7. 写会话是临界区：换账号先清旧令牌，换会话号防会话固定，先写身份再放令牌。
    //      锁保存在会话属性里，changeSessionId() 之后仍是同一把锁。
    ReentrantLock lock = sessionLocks.getLock(session);
    lock.lock();
    try {
      UserInfo previous = currentUser(session);
      if (previous != null && !user.getId().equals(previous.getId())) {
        tokens.clear(session);
      }
      request.changeSessionId();
      session.setAttribute(USER_ATTRIBUTE, user);
      tokens.save(session, stored);
    } finally {
      lock.unlock();
    }
    // 8. 303 回到最初想访问的页面，由浏览器重新请求并再次经过守卫
    return URI.create(transaction.getTargetPath());
  } catch (SsoClientException e) {
    HttpStatus status = e.isUnavailable() ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_REQUEST;
    throw new ResponseStatusException(status, e.getMessage());
  } catch (IllegalStateException invalidated) {
    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "登录会话已失效，请从业务入口重试");
  }
}

/** 普通单点登录：令牌必须属于本系统、字段齐全，且 page_code 为空。 */
private void validateIssuedToken(TokenData issued) {
  if (issued == null
      || !StringUtils.hasText(issued.getAccessToken())
      || !StringUtils.hasText(issued.getRefreshToken())
      || !StringUtils.hasText(issued.getOpenid())
      || !config.getClientId().equals(issued.getClientId())
      || issued.getPageCode() != null) {
    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "SSO 返回的 Token 绑定不匹配");
  }
}

/** 校验结果必须同时满足：active=true、属于本系统、page_code 为空、uid 等于令牌持有人。 */
private boolean matches(ActiveTokenData checked, StoredToken token) {
  return checked != null
      && checked.isActive()
      && config.getClientId().equals(checked.getClientId())
      && checked.getPageCode() == null
      && token.getSubject().equals(checked.getUid());
}

/** SSO 不可达时失败关闭（502/503），不能当成“未登录”或“已授权”。 */
private ActiveTokenData checkOrFailClosed(String accessToken) {
  try {
    return sso.checkAccessToken(accessToken);
  } catch (SsoClientException e) {
    throw new ResponseStatusException(
        e.isUnavailable() ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_GATEWAY, e.getMessage());
  }
}
```

**怎么算做对了**：完整登录后浏览器回到最初想去的页面；重复打开同一回调报“登录事务不存在、过期或已使用”；`error=access_denied` 时提示无权限且不再跳平台。

---

### 步骤 7：建立本地会话与账号映射

**目标**：把平台身份可靠地落到本系统用户上，由本地系统决定用户能做什么。

**要做什么**：

- 令牌（`accessToken`、`refreshToken` 及过期信息）只保存在**服务端**会话里；浏览器只拿到本地会话 Cookie（示例 `B_DEMO_SESSION`，`HttpOnly`、`SameSite=Lax`，HTTPS 下加 `Secure`，示例超时 30 分钟）。
- 会话里保存平台用户 `UserInfo`（`id`、`userCode`、`name`、`companyCode`、`enableStatus`）。
- **账号映射**：普通单点登录直接用 `UserInfo.id`（平台用户编号）作为本系统身份；如果你们已有本地用户表，按下面的“方案 B”示例按平台编号查本地用户、把本地主键也存进会话（示例没有建表，只在会话里存平台用户对象）。
- 每次访问仍按本地角色、组织、数据范围做权限检查，**不要**用平台返回的字段直接放行。

**示例代码**（会话读写 `backend/src/main/java/com/dcs4/ssoclient/auth/PageAccessService.java` 的 `currentUser()`）：

```java
public UserInfo currentUser(HttpSession session) {
  if (session == null) {
    return null;
  }
  Object value = session.getAttribute(USER_ATTRIBUTE);
  return value instanceof UserInfo ? (UserInfo) value : null;
}
```

**业务示例（方案 B：对接已有本地用户表）**：平台用户编号存到本地用户表的 `platform_user_id` 字段（唯一索引），查询与启停判断换成你们自己的用户服务：

```java
/** 【业务示例】按平台用户编号查本地用户；本地用户表需有 platform_user_id 唯一索引。 */
public LocalUser resolveLocalUser(UserInfo platformUser) {
  LocalUser local = localUserRepository.findByPlatformUserId(platformUser.getId());
  if (local == null || !local.isEnabled()) {
    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "本地账号未开通或已停用");
  }
  return local;
}
```

调用时机：在 `completeCallback()` 第 5 步拿到 `UserInfo` 并校验通过之后、写会话之前；把 `local.getId()` 一起存进会话（如 `session.setAttribute("localUserId", local.getId())`），后续页面与接口的权限判断都按这个本地编号加载角色与数据范围。查不到或已停用时抛出 403，不建立本地会话。

> 若需要“平台用户 ↔ 本地账号”的强绑定校验（`externalUserId`、本地账号启停、解绑后立即失效），见 [外部账号绑定接入改造分步指南](外部账号绑定接入改造分步指南.md)；普通单点登录不需要。

**怎么算做对了**：切换不同账号登录后，本地会话不残留上一账号的令牌与身份；不同角色用户看到的菜单和数据由本地权限决定。

---

### 步骤 8：令牌刷新与失效处理

**目标**：AccessToken 过期或失效时无感续期，同时避免 RefreshToken 重放导致整组授权被撤销。

**要做什么**：校验失败后走“单飞刷新”：按会话加锁，拿到锁先**重读令牌**——如果等待期间别的线程已经刷新成功，直接校验并复用新令牌，绝不再消费一次 `refresh_token`；确认仍需刷新才调用一次刷新。新令牌对校验通过后整体替换；失败分支按 1.4 节清理。

**超时和失败要分清**（失败关闭，但处理方式不同）：

| 场景 | 本地令牌 | 当前请求 | 下一次请求 |
| --- | --- | --- | --- |
| 快路径 `checkAccessToken` 超时 / SSO 不可达 | **保留**（令牌可能仍有效，只是没问到） | 返回 503，不放行、不跳登录 | 再校验一次；恢复后继续用原令牌 |
| 刷新 `/token` 超时（旧 `refresh_token` 可能已被消费） | **清除** | 返回 503 | 重新走授权 |
| 刷新成功但新令牌校验超时 | **清除**（新令牌无法确认，旧值已作废） | 返回 503 | 重新走授权 |
| 刷新返回业务失败（如 `code=400`） | **清除** | 重新授权（302） | 重新走授权 |

**示例代码**（`auth/PageAccessService.java` 的 `refreshSingleFlight()` 与 `tryRefresh()`【核心方法】，已去掉页面编码参数；调用 `tryRefresh()` 前必须已持有当前会话锁）：

```java
/**
 * 单飞刷新：同一会话内只允许一个线程真正调用 /token 刷新。
 * 拿到会话锁后先重读令牌：
 * 1. 已被清空（退出、换用户或前一次刷新失败）→ 返回 null，交给调用方重新授权；
 * 2. 令牌对象已被别的线程替换：
 *    2a. 持有人变了（请求执行期间换了账号）→ 直接返回 null 终止原请求，不清新账号的授权；
 *    2b. 同一账号已刷新成功 → 校验新令牌，通过就直接复用，不再消费 refresh_token；
 * 3. 会话当前用户与令牌持有人不一致 → 清掉令牌并返回 null，绝不拿旧用户的令牌去刷新；
 * 4. 确认仍需刷新时，才在锁内调用一次 tryRefresh。
 */
private StoredToken refreshSingleFlight(HttpSession session, StoredToken stale, UserInfo userAtStart) {
  ReentrantLock lock = sessionLocks.getLock(session);
  lock.lock();
  try {
    StoredToken latest = tokens.get(session);
    if (latest == null) {
      return null;
    }
    if (latest != stale) {
      if (!Objects.equals(stale.getSubject(), latest.getSubject())) {
        return null;   // 请求期间换了账号：终止原请求，新账号的授权保持不动
      }
      ActiveTokenData checked = checkOrFailClosed(latest.getAccessToken());
      if (matches(checked, latest) && userMatchesToken(currentUser(session), latest)) {
        return latest;
      }
    }
    if (!userMatchesToken(currentUser(session), latest)) {
      removeAuthorization(session);
      return null;
    }
    return tryRefresh(session, latest);
  } finally {
    lock.unlock();
  }
}
```

```java
/**
 * 刷新令牌：调用方必须已持有当前会话的锁。
 * 旧 refresh_token 只能消费一次；新令牌校验通过后成对替换，任何失败都先清理本地令牌。
 */
private StoredToken tryRefresh(HttpSession session, StoredToken current) {
  // 1. 没有可用的 refresh_token 时，清掉本地令牌
  if (!StringUtils.hasText(current.getRefreshToken())
      || current.getRefreshExpiresAt() <= nowSeconds()) {
    removeAuthorization(session);
    return null;
  }
  try {
    // 2. 换一对新令牌，并核对签发对象与 page_code
    TokenData refreshed = sso.refresh(current.getRefreshToken());
    validateIssuedToken(refreshed);
    StoredToken replacement = new StoredToken(refreshed, nowSeconds());
    // 3. 新 access_token 再校验一次，通过后才整体替换
    ActiveTokenData checked = sso.checkAccessToken(replacement.getAccessToken());
    if (!matches(checked, replacement)) {
      removeAuthorization(session);
      return null;
    }
    tokens.save(session, replacement);
    return replacement;
  } catch (ResponseStatusException e) {
    // 4. 绑定异常时旧 refresh_token 可能已被消费，不能留着重放
    removeAuthorization(session);
    throw e;
  } catch (SsoClientException e) {
    // 5. 刷新失败：先清理本地令牌；SSO 不可达则当前请求返回 503
    removeAuthorization(session);
    if (e.isUnavailable()) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
    }
    return null;
  }
}

/** 清掉本地令牌（普通单点登录不需要额外清本地身份，会话用户属性由下次登录覆盖）。 */
private StoredToken removeAuthorization(HttpSession session) {
  return tokens.clear(session);
}
```

**要点**：

- 快路径不加锁，只有刷新按会话串行；`refresh_token` 是一次性的，两个线程同时拿旧值去刷新会一个成功、一个失败，失败方清理令牌甚至可能触发令牌族撤销，所以刷新必须“单飞 + 拿到锁后重读”。
- 单飞刷新的锁内包含 `sso.refresh()` 与新令牌 `checkAccessToken` 的网络调用；等待线程拿锁后若复用别人刷新的新令牌，还会再校验一次才返回。这些是单飞的必要代价——除刷新外不要再把网络调用塞进锁里（远端注销已放在锁外）。
- 拿锁重读后先核对会话当前用户与令牌 `openid` 一致；不一致（并发换账号中间态）清掉令牌让调用方重新授权，绝不拿旧用户的令牌去刷新，也不让快路径把旧令牌配上新用户放行。
- 锁保存在会话属性里（`SessionLocks.getLock(session)`），`changeSessionId()` 之后仍是同一把；多实例部署时换成分布式锁，并把令牌存储与会话放到共享存储（如 Redis）。
- 刷新不重试旧 RefreshToken，最多按业务规则重试一次；
- 多实例部署还要保证“发起授权的节点”和“处理回调的节点”能读到同一份 `state` 与登录事务。

**怎么算做对了**：AccessToken 失效后访问页面能无感刷新成功；让 RefreshToken 失效后访问页面自动重新走登录；快路径校验超时返回 503 且保留本地令牌（恢复后仍可用），刷新超时返回 503 且清掉本地令牌（下次必须重新授权）。

---

### 步骤 9（可选）：接入退出入口

> **这是可选步骤**：不做本步骤不影响前面 1～8 步的登录、校验和管控链路，客户端一样能接入 SSO。不提供退出按钮时，本地会话超时（示例 30 分钟）、令牌过期（access 2h；全局会话空闲 30 分钟/绝对 4 小时）或管理员强退后，下一次请求校验（步骤 5）仍会失效并回到 SSO 登录。若产品需要主动退出，建议至少实现 **A. 退出本系统**；**B. 全局单点退出**按需实现（需要“一处退出、全部系统与门户同时失效”时才做）。

**目标**：区分“退出本系统”和“退出整个服务”，按产品需要选做 A / B。

**要做什么**（A 建议做、B 完全可选）：提供对应的后端入口，提交请求带同会话的 CSRF 校验值（示例：`GET /api/csrf` 取 token，请求头 `X-CSRF-TOKEN`）。A 仅清本地会话（示例还会调 SSO `POST /logout` 撤销令牌族，更干净，推荐）；B 额外返回 `GET /logout` 地址供浏览器整页跳转。

**示例代码**（HTTP 入口 `backend/src/main/java/com/dcs4/ssoclient/auth/AuthController.java`）：

```java
/** 退出 B 的全部本地页面授权，不撤销 Portal 的全局登录。 */
@PostMapping("/api/auth/logout/system")
public Map<String, Object> logoutSystem(HttpServletRequest request) {
  // 1. 撤销本系统保存的授权并销毁本地会话。
  LogoutSummary summary = access.logoutSystem(request.getSession(false));
  Map<String, Object> result = new LinkedHashMap<String, Object>();
  result.put("message", "已退出 B 系统；Portal 全局会话未被注销");
  // 2. 返回尝试数和远端确认数，供前端解释退出结果。
  result.put("attempted", Integer.valueOf(summary.getAttempted()));
  result.put("confirmed", Integer.valueOf(summary.getConfirmed()));
  return result;
}

/**
 * 退出整个服务（客户端发起的 SSO 全局单点退出）：
 * 1. 先清理 B 本地全部 Token 与 HttpSession；
 * 2. 返回 SSO 全局登出地址（GET /logout），由前端引导浏览器顶层跳转以清除 SSO_SID Cookie 并销毁全局会话。
 */
@PostMapping("/api/auth/logout/global")
public Map<String, Object> logoutGlobal(HttpServletRequest request) {
  // 1. 清理本地会话并生成 SSO 全局退出跳转地址。
  GlobalLogoutResult globalLogout = access.logoutGlobal(request.getSession(false));
  log.info("[AuthController] 客户端发起全局退出，已销毁本地会话，返回 SSO 全局退出地址: {}",
      globalLogout.getLogoutUrl());
  // 2. 返回本地清理统计与远端跳转 URL，由前端执行整页导航。
  Map<String, Object> result = new LinkedHashMap<String, Object>();
  result.put("message", "本地会话已清除，正在跳转统一认证中心注销全局会话...");
  result.put("attempted", Integer.valueOf(globalLogout.getAttempted()));
  result.put("confirmed", Integer.valueOf(globalLogout.getConfirmed()));
  result.put("logoutUrl", globalLogout.getLogoutUrl());
  return result;
}
```

业务逻辑 `backend/src/main/java/com/dcs4/ssoclient/auth/PageAccessService.java`（普通单点登录只有一组令牌，`logoutSystem` 直接清掉它；页面受控模式才需要遍历多页令牌）：

```java
/** 撤销本系统令牌并销毁本地会话；不等同于 Portal 全局退出。 */
public LogoutSummary logoutSystem(HttpSession session) {
  if (session == null) {
    return new LogoutSummary(0, 0);
  }
  // 1. 锁内完成“取令牌 → 清空 → 销毁会话”：期间并发的刷新、回调写入、退出都要排队，
  //    不会在清空之后又写回一个没人撤销的新令牌，也不会在远端注销期间继续用旧令牌放行。
  StoredToken token;
  ReentrantLock lock;
  try {
    lock = sessionLocks.getLock(session);
  } catch (IllegalStateException invalidated) {
    return new LogoutSummary(0, 0);
  }
  lock.lock();
  try {
    token = tokens.clear(session);
    session.invalidate();
  } catch (IllegalStateException invalidated) {
    // 另一个并发退出已经销毁了会话
    return new LogoutSummary(0, 0);
  } finally {
    lock.unlock();
  }
  if (token == null) {
    return new LogoutSummary(0, 0);
  }
  // 2. 远端注销是网络调用，不持锁
  int confirmed = 0;
  try {
    if (sso.logout(token.getAccessToken())) {
      confirmed++;
    }
  } catch (SsoClientException ignored) {
    // 远端注销失败不影响本地退出，令牌在平台侧会自然过期
  }
  return new LogoutSummary(1, confirmed);
}

/**
 * 【全局单点退出（RP-Initiated Single Logout）】
 * 1. 先调用 logoutSystem 撤销本系统令牌并销毁本地 HttpSession；
 * 2. 从固定回调地址推导系统首页地址，确保与 SSO 登记的 sysAddress 同源；
 * 3. 生成 SSO 全局登出地址（GET /logout），供浏览器顶层跳转清除 SSO_SID 并销毁全局会话。
 */
public GlobalLogoutResult logoutGlobal(HttpSession session) {
  LogoutSummary summary = logoutSystem(session);
  String postLogoutRedirectUri = URI.create(config.getCallbackUrl()).resolve("/").toString();
  String logoutUrl = sso.globalLogoutUrl(postLogoutRedirectUri);
  return new GlobalLogoutResult(summary.getAttempted(), summary.getConfirmed(), logoutUrl);
}
```

浏览器直接 GET 触发全局退出的入口 `AuthController.logoutGlobalGet()` 见同一源码文件。

**要点**：

- **全局退出必须整页导航**：拿到 `logoutUrl` 后只能用 `window.location.href = logoutUrl`、`location.assign(logoutUrl)`、`<a href>`、`<form>` 或后端 302，让浏览器顶层访问 SSO 的 `GET /logout`。**不得用 `router.push`**（只改前端路由，根本不会请求 SSO），**不得用 `fetch`/`axios`**（跨站 XHR 带不上 `SameSite=Lax` 的 `SSO_SID`，也不会让浏览器换页）。否则本地会话清了、平台全局会话还在，用户去别的系统仍然免登。
- 仅退出本系统（`POST /api/auth/logout/system`）可以用 XHR，不需要整页跳转。
- 全局退出的 `post_logout_redirect_uri` 必须与平台登记的系统地址同源，否则平台拒绝；本地退出不撤销平台全局会话，再次进入可能免密静默授权，这是预期行为。

**怎么算做对了**（实现哪个检查哪个，都未实现可跳过本步）：仅退出本系统后平台登录仍有效；全局退出后浏览器 `SSO_SID` 被清除、再访问受保护页面必须重新输入密码、原 `access_token` 再校验不再有效（平台日志 `revokedClientFamilies` 可能为 0，原因见 1.8 节说明）。

---

### 步骤 10：日志脱敏、代理与部署检查

**目标**：上线前排除泄密和同源问题。

**要做什么**：

1. **日志**：只记路径、状态码、耗时、脱敏后的用户标识；禁止输出 `client_secret`、`code`、Token、Cookie、完整回调 URL。Nginx 访问日志用 `$uri` 记路径，避免记录查询串。
2. **两组地址（关键）**：平台侧的门户登录页与 SSO 授权入口必须同主机名（由平台管理员保证）；客户端侧的浏览器访问入口、平台登记的系统地址、`B_CALLBACK_URL` 三者必须一致（见 0.3.1 节）。**客户端可以独立部署在其他服务器或域名下，不要求和 SSO 同主机**；客户端在反向代理后面时，三者都填代理入口地址。全局退出回跳必须与登记的系统地址严格同源。
3. **HTTPS**：生产用 HTTPS 时，登记和配置都用 HTTPS 地址，后端设 `COOKIE_SECURE=true`。
4. **代理**：把首页、静态资源、`/api/`、业务页面和回调都转发到客户端后端，保留原路径并带上 `Host`、`X-Forwarded-Proto`。若客户端经 Nginx 等反向代理对外，平台登记和 `B_CALLBACK_URL` 都填代理入口地址（即浏览器看到的地址），代理再转发到实际后端（如 `127.0.0.1:18085`）。客户端与平台分属不同主机或域名时，不需要把两者收口到同一地址。更多 Nginx 配置说明见 [配置与访问地址](../原理与参考/配置与访问地址.md) 第 5 节。
5. **超时与失败关闭**：后端调平台设短超时（默认连接 2s、读取 3s）；平台超时返回 503，不放行、不自动重跳。
6. **密钥保管**：`client_secret` 只由后端负责人保管，放配置中心或密钥存储；遗失或轮换找平台管理员重置后更新配置并重启。
7. **多实例部署**：示例把本地会话（`HttpSession`）、`state` 登录事务、刷新锁都放在**单机内存**里（锁对象还存在会话属性中，不参与序列化共享）；多实例（集群/双活）部署时必须改用共享存储（如 Spring Session + Redis）和分布式锁（或至少配会话粘滞），否则会出现登录态丢失、`state` 找不到（回调 400）、并发刷新导致一次性 `refresh_token` 被重放而撤销令牌族。未做这项改造前只部署**单实例**。

**怎么算做对了**：抽查应用日志和代理日志不含敏感值；跨机部署后登录、退出全流程正常。

---

## 前端对接要求（单独小节，不是改造步骤）

> 前面 10 步讲的是**客户端后端**怎么改；但“不改前端也能接入”有一个前提——浏览器在关键节点要做**整页导航**。这一节把前端相关的事集中说清楚：**哪些必须、哪些可选、哪些写法一定不行**。它不计入改造步骤；满足下面 3 条“必须项”通常**一行前端代码都不用改**。

### 一句话理解

前端**不需要**画 SSO 登录页、不需要调平台接口、不需要保存任何令牌。浏览器只负责三件事：**把用户整页导航到要访问的业务页面**、**不要拦截平台回调**、**全局退出时整页跳到 `logoutUrl`**。其它全部在客户端后端完成。

### 必须项（第 3 条仅在提供全局退出时适用，其余少一条就接不上）

| # | 要求 | 正确做法 | 做不到 / 错误写法的后果 |
| --- | --- | --- | --- |
| 1 | **进入受保护页面靠整页导航**（见步骤 5） | 菜单、卡片用 `<a href="/pages/orders">`，或地址栏输入、表单提交、后端 302；未登录时由客户端后端 302 到平台 `/authorize` | SPA 用 `router.push('/login')` 在自己路由里画登录框，或 `fetch('/authorize')`：浏览器要么根本没访问 `/authorize`，要么收到 302 也不换页，平台登录页不显示、`SSO_SID` 写不进去。**这种前端必须加一次整页跳转 `location.assign(loginUrl)`，或由 SSO 增加后端代办登录** |
| 2 | **固定回调不能被前端拦截**（见步骤 6） | `/api/auth/callback` 必须交给客户端后端处理；Vue Router / React Router 的 history 路由、全局鉴权守卫要**排除这个路径** | 前端路由先把 `/api/auth/callback` 接走了，后端拿不到 `code` 和 `state`，一次性 `state` 还可能被白白消耗，登录直接失败 |
| 3 | （仅当提供全局退出时）**全局退出必须整页跳到 `logoutUrl`**（见步骤 9；不提供退出入口可跳过本条） | `window.location.href = logoutUrl`、`location.assign(logoutUrl)`，或 `<a href>`、`<form>`、后端 302 | `router.push(logoutUrl)` 只改前端路由、根本不请求 SSO；`fetch(logoutUrl)` / `axios.get(logoutUrl)` 跨站带不上 `SameSite=Lax` 的 `SSO_SID`，也不会换页。结果是本地会话清了、平台全局会话还在，用户去别的系统依然免登 |

前两条以及第 3 条（若实现）归根结底是一句话：**`SSO_SID` 是平台域名下的 Cookie，只有浏览器本人整页访问平台（`/authorize`、`/logout`）时才发得出去、清得掉**；后端和 XHR 只能传话，替代不了浏览器走这一趟。

### 可选项 / 取决于客户端自身（不是接入 SSO 的前提）

| 项目 | 什么时候需要 | 说明 |
| --- | --- | --- |
| 401 自动整页跳转 | 有 XHR/JSON 数据接口，且希望用户会话过期后不用手动刷新 | 后端 401 返回 `{message, loginUrl}` 时，可在请求拦截器里 `location.assign(loginUrl)` 整页跳转；不做也能用——过期后用户刷新页面或重新点链接就会重新走 302，只是体验降级 |
| `X-CSRF-TOKEN` 请求头 | 客户端后端开启了 Spring Security CSRF（示例即如此） | 这是客户端自己的 CSRF 防护，与 SSO 无关；示例在 `POST` 前先 `GET /api/csrf` 再带 `X-CSRF-TOKEN`，沿用旧 CSRF 机制或豁免则不需要 |
| 退出按钮 / 退出入口 | 客户端有退出 UI（可选） | 示例 `App.vue` 的两个退出按钮只是演示；真实系统复用已有退出入口即可；**若提供退出入口**，后端退出接口必须实现（见步骤 9），不提供可跳过；`POST /api/auth/logout/system` 用 XHR 就行 |
| 无权限 / 登录失败提示 | 希望提示更友好 | 回调 403、`access_denied`、平台不可达等由客户端后端返回错误页或 JSON，前端统一提示并提供返回入口，**不要自动循环跳转** |
| 首页展示当前用户 / 有效令牌数 | 仅演示或调试 | `GET /api/auth/me` 返回的 `authorizedTokenCount` 只作展示，不代替服务端校验 |
| 示例 `frontend/src/api.ts`、`App.vue` | 照抄本 demo 运行时 | 见附录 C；其它客户端按自己的框架写等价实现即可 |

### 对照：正确与错误写法

下面列出前端最容易写错的几处，✅ 为正确写法，❌ 为会导致登录或退出失效的写法：

```ts
// ✅ 1. 去登录：浏览器整页导航（菜单/链接直接指向受保护页面，由后端 302 到平台）
window.location.href = '/pages/orders'

// ✅ 2. 仅退出本系统：XHR 即可
await request('/api/auth/logout/system', 'POST')

// ✅ 3. 全局退出：先调后端拿 logoutUrl，再由浏览器整页跳转
const result = await request('/api/auth/logout/global', 'POST')
window.location.href = result.logoutUrl
```

```ts
// ❌ 用前端路由或 XHR 发起平台授权：不发整页请求或收到 302 不换页
router.push('/authorize?client_id=...')
await fetch('http://192.9.230.21:19089/oauth2Server/oauth2/authorize?...')

// ❌ 全局退出只换前端路由 / 用 XHR 调 GET /logout
router.push(result.logoutUrl)
await fetch(result.logoutUrl)

// ❌ 前端路由把固定回调截走（history 模式必须排除该路径）
{ path: '/api/auth/callback', component: SsoCallbackPage }
```

### 与正文步骤的对应

| 正文位置 | 本节对应 | 备注 |
| --- | --- | --- |
| 步骤 5（后端登录守卫） | 必须项 1 | 后端 302 能否生效，取决于浏览器是否整页进入受保护页面 |
| 步骤 6（固定回调） | 必须项 2 | 回调路径要漏到后端，不能被 SPA 路由接走 |
| 步骤 9（可选退出） | 必须项 3（仅全局退出时） | 仅退出本系统可 XHR；全局退出只能整页跳；不提供退出入口可跳过 |
| 附录 C（示例前端代码） | 可选项 | 仅供对照 demo，其它系统不用照抄 |

> **快速自查**：在前端代码里搜 `router.push` 和 `fetch`，确认没有用它们做“去登录”或“全局退出”；再搜 `/api/auth/callback`，确认没有前端路由接管。

---

## 第 3 部分：接入完成自查表

下面核对的是**接入方自己的业务系统**。示例只演示平台身份和系统级授权；用本地账号方案时，先完成步骤 7 的账号查询和权限检查再验证。

| 场景 | 预期结果 |
| --- | --- |
| 首次从业务入口访问 | 跳平台登录，登录后回到原业务页面 |
| 同一会话访问第二个业务页面 | 免重复输入密码（系统级授权复用），后端仍逐次校验令牌与本地权限 |
| 平台已登录但本地账号未开通/停用 | 本地拒绝建立会话并提示；平台登录保持有效 |
| 已登录但无本地业务权限 | 页面或接口按本地权限拒绝 |
| 仅退出本系统（若实现退出入口） | 本地会话清理，本系统令牌被撤销；平台登录仍有效，再次进入可免密 |
| 全局单点退出（若实现退出入口） | 平台登录失效，再访问受保护页面必须重新登录 |
| 平台认证服务不可达 | 当前请求返回 503 并提示稍后重试，不放行、不循环跳转 |
| 重复打开/伪造回调 | 报“登录事务不存在、过期或已使用”，不建立会话 |
| 直接访问未授权 URL | 后端 302 到平台登录，而不是返回页面内容 |

---

## 附录 A：步骤与示例源码对照

以下路径均相对于 `backend/src/main/java/com/dcs4/ssoclient/`。

| 步骤 | 示例代码 | 职责 |
| --- | --- | --- |
| 1、2 配置 | `config/SsoConfig.java`、`backend/src/main/resources/application.yml`、根目录 `.env.example` | 读取并校验协议前缀、客户端凭据、回调地址、超时；不带模式开关 |
| 3 客户端 | `sso/SsoClient.java`、`sso/SsoGateway.java`、`sso/SsoModels.java` | 全部 SSO HTTP 调用与响应模型 |
| 4 登录事务 | `auth/LoginStateStore.java` | `begin()` 保存目标，`consume()` 一次性取出，10 分钟过期 |
| 5 守卫 | `demo/PageController.java`、`auth/PageAccessService.java` 的 `enter()` | 页面/接口统一入口：校验、刷新或跳转授权 |
| 6 回调 | `auth/AuthController.java` 的 `callback()`、`auth/PageAccessService.java` 的 `completeCallback()` | 固定回调处理主流程，303 回原路径 |
| 7 会话 | `auth/PageTokenStore.java`、`auth/LoginStateStore.java` | 服务端令牌/登录事务存储（示例仓库为三模式共用：令牌表 `ConcurrentHashMap`、事务表 `LinkedHashMap` 加短锁，首次建表用固定锁；普通单点登录只有一组令牌，本文精简为单属性 `TokenStore`） |
| 8 刷新 | `auth/PageAccessService.java` 的 `enter()` / `stillCurrent()` / `beginLogin()` / `refreshSingleFlight()` / `tryRefresh()`、`auth/SessionLocks.java` | 快路径无锁校验，放行前短暂拿锁核对令牌与身份仍是本次校验的那一份；仅刷新按会话单飞串行（锁存会话属性，`changeSessionId()` 后不换锁）；换号请求终止；登录事务失败换新会话重试 |
| 9 退出（可选） | `AuthController` 的 `logoutSystem()` / `logoutGlobal()`，`PageAccessService` 对应方法 | 本系统退出与全局退出；退出在会话锁内“取快照 → 清令牌 → 销毁会话”，再在锁外逐个远端撤销 |
| 10 代理与部署 | [配置与访问地址](../原理与参考/配置与访问地址.md) 第 5 节 | Nginx 转发、HTTPS 与日志脱敏 |

## 附录 B：示例客户端接口速查（便于对照阅读）

| 本地接口 | 作用 |
| --- | --- |
| `GET /` | 示例首页（“业务系统 B”） |
| `GET /pages/orders`、`/pages/reports`、`/pages/operations` | 受保护业务页面，进入前走后端守卫 |
| `GET /api/auth/callback` | 固定回调 |
| `GET /api/auth/me` | 首页展示当前本地用户与有效令牌数 |
| `GET /api/csrf` | 取本地 CSRF 校验值（请求头 `X-CSRF-TOKEN`） |
| `POST /api/auth/logout/system` | 退出本系统（撤销本系统令牌并清本地会话） |
| `POST /api/auth/logout/global` | 退出整个服务（返回平台全局退出地址） |
| `POST /api/auth/logout/page/{pageCode}` | 页面受控模式下退出单个页面授权（普通单点登录用不到） |

接口字段的权威样例以平台管理员提供的《SSO 接口文档》为准，本文与 [SSO协议摘要](../原理与参考/SSO协议摘要.md) 保持一致。

---

## 附录 C：示例客户端前端代码（可跳过，其他系统不需要）

> 以下是示例客户端 `frontend/` 的请求封装与两个退出函数，**仅供对照 demo 运行**。其他业务系统不需要照抄；前端必须满足的 3 条硬约束与可选项集中写在正文的 **“前端对接要求（单独小节）”** 里（分别对应步骤 5、6、9）。

```ts
// 只调用 B 系统的同源接口；远端 SSO 请求由 B 后端完成。
export async function request(path: string, method: 'GET' | 'POST' = 'GET') {
  // 1. POST 先取得本地 CSRF Token，它不是 SSO AccessToken。
  const headers: Record<string, string> = {}
  if (method === 'POST') {
    const csrfResponse = await fetch('/api/csrf')
    if (!csrfResponse.ok) {
      throw new Error('无法取得 CSRF Token')
    }
    const csrfData = await csrfResponse.json()
    headers['X-CSRF-TOKEN'] = csrfData.token
  }

  // 2. 发起同源请求，浏览器自动携带 B 系统的会话 Cookie。
  const response = await fetch(path, { method, headers })

  // 3. 先读文本，再尝试解析 JSON；Spring 默认错误页可能不是 JSON。
  const text = await response.text()
  let data: any = {}
  if (text) {
    try {
      data = JSON.parse(text)
    } catch {
      // 保持空对象，后续按 HTTP 状态给出通用错误提示。
    }
  }

  // 4. 失败时优先使用后端 message，没有消息时显示状态码。
  if (!response.ok) {
    let message = data.message
    if (!message) {
      message = `请求失败 (${response.status})`
    }
    throw new Error(message)
  }
  return data
}
```

```ts
// frontend/src/App.vue（<script setup lang="ts"> 中的两个退出函数，request 来自 ./api）
// 【可选示例】两个退出按钮只是演示调用后端退出接口，不是接入 SSO 的硬性要求；
// 真实系统复用已有退出入口即可；若提供退出入口，本地退出后端入口要实现，全局退出按钮可选；不提供退出入口也可跳过（见步骤 9）。

// 退出整个服务：先由 B 后端清理本地 Token 与会话，再整页跳转到 SSO GET /logout 销毁全局会话与 SSO_SID Cookie。
async function logoutGlobal() {
  // 1. 显示处理中状态，调用 B 后端全局退出接口。
  busy.value = true
  try {
    const result = await request('/api/auth/logout/global', 'POST')
    log(result.message || '正在退出整个服务...')
    // 2. 浏览器顶层导航到 SSO 全局登出端点；SSO 清理 Cookie 后会自动 302 回跳 B 首页。
    if (result.logoutUrl) {
      window.location.href = result.logoutUrl
      return
    }
  } catch (error) {
    let message = '全局退出失败'
    if (error instanceof Error) {
      message = error.message
    }
    log(message)
  } finally {
    // 3. 若未发生整页跳转，恢复本地状态与按钮可用性。
    try {
      await refresh()
    } catch {
      log('刷新本地状态失败，请检查后端连接')
    } finally {
      busy.value = false
    }
  }
}

async function logoutSystem() {
  // 1. 显示处理中状态，再调用本地退出接口。
  busy.value = true
  try {
    const result = await request('/api/auth/logout/system', 'POST')
    log(`${result.message}，SSO 确认 ${result.confirmed}/${result.attempted}`)
  } catch (error) {
    let message = '退出失败'
    if (error instanceof Error) {
      message = error.message
    }
    log(message)
  } finally {
    // 2. 无论刷新是否成功，都要解除按钮的处理中状态。
    try {
      await refresh()
    } catch {
      log('刷新本地状态失败，请检查后端连接')
    } finally {
      busy.value = false
    }
  }
}
```

示例的 `api.ts` 对非 2xx 响应直接抛错（页面入口由后端 302 负责整页跳转）。如果你的数据接口返回 401 + `loginUrl`，在 `request()` 的 `!response.ok` 分支前加一段整页跳转即可：`if (response.status === 401) { const body = await response.json(); if (body.loginUrl) { location.assign(body.loginUrl); return; } }`。

---

## 附录 D：本模式基础代码（响应模型与辅助类）

正文各步骤为了讲清流程，只贴了核心方法；这里把用到的响应模型、结果类和辅助方法按本模式精简后集中列出。**标注为完整类的代码可以复制后改包名使用；标注为方法片段的代码放进 `PageAccessService` 对应位置。**

### D.1 SSO 响应模型 `sso/SsoModels.java`【完整类】

`SsoClient`、`PageAccessService`、令牌存储都依赖这些模型。尤其是 `@JsonProperty` 的上/下划线映射：写错会出现“接口调用成功但令牌字段为空”。

```java
package com.dcs4.ssoclient.sso;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.Serializable;

/**
 * 只定义本模式用到的 SSO 响应字段；未知字段由 Jackson 忽略。
 * 注意下划线映射：响应里是 access_token、refresh_token、expires_in、refresh_expires_in、
 * client_id、page_code，只靠 Java 驼峰字段名会解析不到值。
 */
public final class SsoModels {
  private SsoModels() {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class ApiEnvelope {
    private int code;
    private boolean success;
    private String message;
    private JsonNode result;

    public int getCode() { return code; }
    public void setCode(int code) { this.code = code; }
    public boolean isSuccess() { return success; }
    public void setSuccess(boolean success) { this.success = success; }
    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }
    public JsonNode getResult() { return result; }
    public void setResult(JsonNode result) { this.result = result; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class TokenData {
    @JsonProperty("access_token")
    private String accessToken;
    @JsonProperty("refresh_token")
    private String refreshToken;
    @JsonProperty("expires_in")
    private long expiresIn;
    @JsonProperty("refresh_expires_in")
    private long refreshExpiresIn;
    @JsonProperty("client_id")
    private String clientId;
    @JsonProperty("page_code")
    private String pageCode;
    private String openid;

    public String getAccessToken() { return accessToken; }
    public void setAccessToken(String accessToken) { this.accessToken = accessToken; }
    public String getRefreshToken() { return refreshToken; }
    public void setRefreshToken(String refreshToken) { this.refreshToken = refreshToken; }
    public long getExpiresIn() { return expiresIn; }
    public void setExpiresIn(long expiresIn) { this.expiresIn = expiresIn; }
    public long getRefreshExpiresIn() { return refreshExpiresIn; }
    public void setRefreshExpiresIn(long refreshExpiresIn) { this.refreshExpiresIn = refreshExpiresIn; }
    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId; }
    public String getPageCode() { return pageCode; }
    public void setPageCode(String pageCode) { this.pageCode = pageCode; }
    public String getOpenid() { return openid; }
    public void setOpenid(String openid) { this.openid = openid; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class ActiveTokenData {
    private boolean active;
    private String uid;
    @JsonProperty("client_id")
    private String clientId;
    @JsonProperty("page_code")
    private String pageCode;

    public boolean isActive() { return active; }
    public void setActive(boolean active) { this.active = active; }
    public String getUid() { return uid; }
    public void setUid(String uid) { this.uid = uid; }
    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId; }
    public String getPageCode() { return pageCode; }
    public void setPageCode(String pageCode) { this.pageCode = pageCode; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class UserInfo implements Serializable {
    private static final long serialVersionUID = 1L;
    private String id;
    private String userCode;
    private String name;
    private String companyCode;
    private Integer enableStatus;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getUserCode() { return userCode; }
    public void setUserCode(String userCode) { this.userCode = userCode; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getCompanyCode() { return companyCode; }
    public void setCompanyCode(String companyCode) { this.companyCode = companyCode; }
    public Integer getEnableStatus() { return enableStatus; }
    public void setEnableStatus(Integer enableStatus) { this.enableStatus = enableStatus; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class LogoutData {
    private boolean revoked;

    public boolean isRevoked() { return revoked; }
    public void setRevoked(boolean revoked) { this.revoked = revoked; }
  }

  /** 令牌只放在服务端会话；保存时同时记下过期时间，刷新与退出都以整组对象为单位。 */
  public static class StoredToken implements Serializable {
    private static final long serialVersionUID = 1L;
    private final String accessToken;
    private final String refreshToken;
    private final String subject;
    private final long accessExpiresAt;
    private final long refreshExpiresAt;

    public StoredToken(TokenData data, long nowSeconds) {
      this.accessToken = data.getAccessToken();
      this.refreshToken = data.getRefreshToken();
      this.subject = data.getOpenid();
      this.accessExpiresAt = nowSeconds + Math.max(0L, data.getExpiresIn());
      this.refreshExpiresAt = nowSeconds + Math.max(0L, data.getRefreshExpiresIn());
    }

    public String getAccessToken() { return accessToken; }
    public String getRefreshToken() { return refreshToken; }
    public String getSubject() { return subject; }
    public long getAccessExpiresAt() { return accessExpiresAt; }
    public long getRefreshExpiresAt() { return refreshExpiresAt; }
  }
}
```

### D.2 结果类（`PageAccessService` 内的静态嵌套类）【完整类片段】

这三个结果类直接放在 `PageAccessService` 末尾（与示例源码一致），供 `enter()`、退出方法和控制器返回使用：

```java
/** 以下三个结果类是 PageAccessService 内部的静态嵌套类，与示例源码一致。 */
public static final class AccessResult {
  private final boolean allowed;
  private final URI redirect;
  private final UserInfo user;

  private AccessResult(boolean allowed, URI redirect, UserInfo user) {
    this.allowed = allowed;
    this.redirect = redirect;
    this.user = user;
  }

  public static AccessResult allowed(UserInfo user) {
    return new AccessResult(true, null, user);
  }

  public static AccessResult redirect(URI target) {
    return new AccessResult(false, target, null);
  }

  public boolean isAllowed() { return allowed; }
  public URI getRedirect() { return redirect; }
  public UserInfo getUser() { return user; }
}

public static final class LogoutSummary {
  private final int attempted;
  private final int confirmed;

  private LogoutSummary(int attempted, int confirmed) {
    this.attempted = attempted;
    this.confirmed = confirmed;
  }

  public int getAttempted() { return attempted; }
  public int getConfirmed() { return confirmed; }
}

public static final class GlobalLogoutResult {
  private final int attempted;
  private final int confirmed;
  private final String logoutUrl;

  private GlobalLogoutResult(int attempted, int confirmed, String logoutUrl) {
    this.attempted = attempted;
    this.confirmed = confirmed;
    this.logoutUrl = logoutUrl;
  }

  public int getAttempted() { return attempted; }
  public int getConfirmed() { return confirmed; }
  public String getLogoutUrl() { return logoutUrl; }
}
```

### D.3 会话读取与时间辅助方法【方法片段，放进 `PageAccessService`】

`PageAccessService` 通过它们读写会话身份，并统一计算令牌过期时间：

```java
private static final String USER_ATTRIBUTE = PageAccessService.class.getName() + ".user";

/** 读取会话里的平台用户；未登录或会话不存在时返回 null。 */
public UserInfo currentUser(HttpSession session) {
  if (session == null) {
    return null;
  }
  Object value = session.getAttribute(USER_ATTRIBUTE);
  return value instanceof UserInfo ? (UserInfo) value : null;
}

/** 统一计算令牌过期时间用的秒级时间戳。 */
private long nowSeconds() {
  return System.currentTimeMillis() / 1000L;
}
```

以上代码已按本模式精简，接入时按实际包名与依赖调整即可；各接口的请求、响应与判定规则见正文第 1 部分。
