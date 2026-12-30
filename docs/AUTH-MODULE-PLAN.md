# 登录模块改造方案

日期：2026-12-29
状态：已实现，安装与恢复步骤见 [配置文档](CONFIGURATION.md#登录模块linux)
范围：Linux 先行；Windows 后续按同一契约补齐

## 1. 目标与决策

在 MoeShelf 门户中增加独立「登录模块」，提供账号登录与「记住我」能力。
登录模块做成独立进程、独立数据目录，由 Portal 按需安装、启动、停用、卸载；
未安装或未启用时不占进程与内存。

已确认决策：

| # | 决策 |
|---|---|
| 1 | 模块形态：同仓库独立 Maven 项目 `auth/`，产出独立 jar；由 Portal 下载、校验并作为子进程托管 |
| 2 | 账号创建：仅管理员创建，不提供公开自助注册 |
| 3 | 所有已登录用户共享游戏库，个人设置与各游戏存档按账号 ID 隔离 |
| 4 | 账号字段：系统生成的唯一 ID + 用户名 + 密码 |
| 5 | 平台：Linux 先上线，Windows 后续补齐 |

非目标（本阶段不做）：

- 公开注册、邮箱验证、找回密码邮件
- 多用户独立游戏库
- 第三方 OAuth / OIDC
- Windows 端模块安装脚本（契约与进程托管代码保持跨平台，界面在 Windows 先行隐藏或提示未支持）

## 2. 现状锚点

- 无登录。访问控制分三层：
  - `portal/src/main/java/io/github/sander_i/security/WriteSecurityInterceptor.java`
    非 GET `/api/**` 可要求 `X-MoeShelf-Write-Token`，豁免 `/api/deploy/`、`/api/admin/`
  - `portal/src/main/java/io/github/sander_i/deploy/DeploySecurity.java`
    部署与管理接口：`X-MoeShelf-Deploy-Token` + CIDR
  - `portal/src/main/java/io/github/sander_i/service/ViewLeaseService.java`
    `moeshelf_view` Cookie，串流代理 `StreamProxyController` 与 WebSocket 握手 `StreamWsBridge` 校验
- 设置：`SettingsService`（H2 `setting` 表、白名单、默认值），运维键在 `ADMIN_KEYS`，
  只能经 `/api/admin/settings`（`AdminSettingsController`）
- 配置页：`portal/frontend/src/views/SettingsView.vue`（Functional 开关、写接口令牌区块）
- 后台管理：`portal/frontend/src/views/AdminView.vue` + `DeployController` 步骤与日志流
- 元件下载：`platform/ArtifactDownloader`、`ArtifactManifest`（Nexus + 镜像链 + SHA256）
- 目录：`PathConfig` 定义 `~/moeshelf/{data,logs,games}`；模块目录新增 `~/moeshelf/modules/auth/`
- 发布：`deploy/release.sh` 读取 `portal/pom.xml` 版本，生成 `release-manifest.json`

## 3. 架构

```
浏览器 ──HTTPS──> Portal (Spring Boot)
                    │  AuthGate：校验签名的会话 Cookie（本地 HMAC 验签，无网络请求）
                    │  AuthController：代理登录/登出/刷新，统一 Set-Cookie
                    │  AuthModuleService：下载/校验/启停/探活/卸载子进程
                    ▼ 127.0.0.1:<随机空闲端口>  X-MoeShelf-Module-Token
                  auth 模块 JVM（java -jar moeshelf-auth-<version>.jar）
                    └─ 独立 H2 文件库：~/moeshelf/data/auth/
```

要点：

- 模块只监听 `127.0.0.1`，外部不可直达；Portal 与模块之间带共享模块令牌（安装/启用时生成的 32 字节随机值）
- 会话令牌使用 HMAC-SHA256 签名，Portal 与模块共享签名密钥；Portal 每请求本地验签，不调用模块
- 模块未安装/未启用时，Portal 不启动子进程，`AuthGate` 为空操作

## 4. 目录与命名

```
auth/                                  独立 Maven 项目
  pom.xml                              版本用 ${revision}，由构建传入
  src/main/java/...                    领域、接口、存储
  src/main/resources/application.yml

portal/src/main/java/io/github/sander_i/auth/
  AuthModuleService.java               生命周期状态机与子进程托管
  AuthModuleState.java                 状态枚举与持久化模型
  AuthGate.java                        会话鉴权拦截器
  AuthSessionVerifier.java             HMAC 验签（不依赖模块进程）
  AuthController.java                  /api/auth/*
  AuthModuleAdminController.java       /api/admin/auth-module/*
  AuthUserAdminController.java         /api/admin/auth/users*

portal/frontend/src/
  views/LoginView.vue                  首位管理员初始化或账号登录
  components/AuthModulePanel.vue       登录模块安装、启停和卸载
  views/SettingsView.vue               保留登录模块入口，支持手机
  views/AdminView.vue                  登录模块及用户管理
  auth.js                              客户端会话状态与拦截
```

运行期文件（Linux，`MOESHELF_ROOT` 默认 `~/moeshelf`）：

| 路径 | 内容 | 权限 |
|---|---|---|
| `modules/auth/auth.jar` | 已下载的模块 jar | 0644 |
| `modules/auth/state.json` | 安装版本、启用标记、端口、模块令牌、签名密钥 | 0600 |
| `data/auth/` | 模块 H2 数据库（用户、会话、记住我令牌） | 0700 |
| `data/logs/auth-module.log` | 模块 stdout/stderr | 0640 |

## 5. 模块内部契约

所有接口只监听回环，必须带 `X-MoeShelf-Module-Token`（常量时间比较）。
路径前缀 `/internal`，POST 使用 JSON。

### 5.1 生命周期与配置

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/internal/health` | 返回 `{ok, version, needsBootstrap, userCount}` |
| POST | `/internal/shutdown` | 优雅停服（Portal 禁用/卸载时调用） |
| GET | `/internal/config` | `{allowAdminCreate: true}` |
| PUT | `/internal/config` | 扩展用；首版固定仅管理员创建 |

### 5.2 认证

| 方法 | 路径 | 请求 | 返回 |
|---|---|---|---|
| POST | `/internal/bootstrap` | `{username, password}` | 仅当 `userCount == 0` 可调用，创建首位管理员 |
| POST | `/internal/login` | `{username, password, remember, ip, userAgent}` | 成功返回 `{user, accessToken, accessExpiresAt, rememberToken?, rememberExpiresAt?}` |
| POST | `/internal/refresh` | `{rememberToken}` | 轮换记住我令牌，返回新的 `{user, accessToken, rememberToken, ...}` |
| POST | `/internal/logout` | `{sid}` 或 `{rememberToken}` | 撤销会话与记住我令牌 |
| POST | `/internal/verify` | `{token}` | 可选，Portal 主路径本地验签用不到 |
| POST | `/internal/revoke-all` | 空 | 撤销全部会话（修改密码/禁用用户/卸载前） |

### 5.3 用户管理（仅管理员会话或管理令牌）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/internal/users` | 列表含 `initialAdmin`，不含密码哈希 |
| POST | `/internal/users` | `{username, password, role}` 创建，服务端生成唯一 ID |
| PATCH | `/internal/users/{id}` | 启用/禁用、修改角色、重置密码。禁止禁用初始管理员 |
| DELETE | `/internal/users/{id}` | 删除账号并撤销其全部会话。禁止删除初始管理员 |

### 5.4 Portal 对外接口

| 方法 | 路径 | 鉴权 | 说明 |
|---|---|---|---|
| GET | `/api/auth/status` | 公开 | `{status, installed, enabled, running, enforcing, needsBootstrap, user}` |
| POST | `/api/auth/bootstrap` | 部署令牌（仅 `needsBootstrap`） | 初始化首位管理员 |
| POST | `/api/auth/login` | 公开 | 登录，Portal 下发 Cookie |
| POST | `/api/auth/logout` | 公开 | 清除 Cookie 并通知模块撤销 |
| POST | `/api/auth/refresh` | 记住我 Cookie | 刷新会话 |
| GET | `/api/auth/me` | 登录 | 当前用户 `{id, username, role}` |
| GET | `/api/admin/auth-module` | 部署令牌 | 模块状态 + 版本 + 端口 + 数据目录 |
| POST | `/api/admin/auth-module/{install,enable,disable,uninstall,refresh}` | 部署令牌 | 生命周期操作；`install` 支持 `source`（`remote` / `local` / `path`）、`packagePath`、`overwrite`，`uninstall` 支持 `purge` 且需二次确认令牌，`refresh` 重读状态并探活 |
| GET/POST/PATCH/DELETE | `/api/admin/auth/users*` | 管理员会话或部署令牌 | 用户管理 |

## 6. 账号、会话与 Cookie

### 6.1 账号

- 唯一 ID：服务端随机生成，`usr_` + 16 位 Crockford Base32（SecureRandom），不可变、不暴露顺序
- 用户名：3–32 字符，允许字母数字及 `_`、`-`；唯一（大小写不敏感）；创建后不可改
- 密码：最小 8 位；BCrypt（cost 10）或 Argon2id（取决于离线仓库可用依赖），哈希绝不出接口、不入日志
- 角色：`ADMIN` / `USER`；首位账号固定为 `ADMIN`
- 账号创建只能由管理员在后台管理完成，模块不提供公开注册接口

### 6.2 访问令牌与 Cookie

访问令牌：`base64url(payload).base64url(HMAC-SHA256(payload, signingSecret))`，
payload 含 `sid`、`sub`（用户 ID）、`role`、`iat`、`exp`。Portal 本地验签并校验过期，
不逐请求访问模块；用户被禁用时模块撤销会话，Portal 在验签后接受一个短时撤销缓存
（TTL ≤ 30 秒，或在修改/禁用/注销时由 Portal 主动清缓存）。

| Cookie | 内容 | 属性 | 有效期 |
|---|---|---|---|
| `moeshelf_auth` | 访问令牌 | HttpOnly; SameSite=Lax; Path=/; TLS 下加 Secure | 勾选记住我 30 天，否则为会话 Cookie；令牌本身 2 小时 |
| `moeshelf_remember` | 随机 256-bit 记住我令牌 | HttpOnly; SameSite=Lax; Path=/api/auth; TLS 下加 Secure | 30 天 |

- 记住我：数据库只存 rememberToken 的 SHA-256；每次 refresh 轮换旧令牌，检测重复使用则撤销整族会话
- 禁用/卸载模块：轮换签名密钥并撤销全部会话，旧 Cookie 立即失效；重新启用需重新登录
- 登录失败限流：按用户名 + 来源 IP 计数，指数退避（如 5 次失败后 30 秒起，上限 15 分钟）；统一错误文案「用户名或密码错误」防枚举

## 7. 模块生命周期

状态机：`NOT_INSTALLED` → `INSTALLED` → `ENABLED`（`DISABLED` 即保留 jar 与数据的未启用状态）。
操作互斥，同一时刻只允许一个生命周期操作；操作日志可经 SSE 回传（复用部署日志流模式）。

### 7.1 安装

1. 按来源读取安装包：`remote` 读取当前版本 Release 的 `release-manifest.json` 并经 `ArtifactDownloader` 下载；
   `local` 读取指定路径 `lib/auth/moeshelf-auth-<version>.tar.gz` 或解压目录 `lib/auth/<version>/`；
   `path` 读取服务器绝对路径的 `.tar.gz`，校验通过后移动到 `lib/auth/moeshelf-auth-<version>.tar.gz` 并删除原文件
2. 校验 `modules.auth` 中的版本、文件名和 SHA256，归档内仅允许预期的两个文件，jar 的 `Implementation-Version` 与 `Start-Class` 必须匹配；校验失败即删除临时文件并报错，正在运行的模块不受影响
3. 未勾选 `overwrite` 且模块已安装时返回 409；覆盖安装先停用启用中的模块，写入 `modules/auth/auth.jar`
4. 普通安装更新 `state.json` 为 `INSTALLED`（原为启用但缺 jar 时保持 `ENABLED`），不自动启动；覆盖安装时启用中的模块自动重启并保持启用

### 7.2 启用

1. 首次启用生成模块令牌与签名密钥（不存在时），写 `state.json`（0600）
2. 创建 `data/auth/`（0700）
3. 使用 Portal 当前 JVM 的 `java.home` 启动：
   `java -jar <root>/modules/auth/auth.jar --server.address=127.0.0.1 --server.port=<空闲端口> --moeshelf.auth.data=<root>/data/auth`
   模块令牌和签名密钥通过子进程环境传入。
   输出重定向到 `data/logs/auth-module.log`
4. 轮询 `/internal/health` 最多 30 秒；成功标记 `ENABLED`
5. 失败：保留日志，状态标记启用但 `running=false`；`AuthGate` 按 fail-closed 处理

### 7.3 禁用

1. 调 `/internal/shutdown`，超时则终止进程
2. 轮换签名密钥（使全部令牌失效）
3. 保留 jar 与数据，状态为未启用

### 7.4 卸载

1. 先禁用
2. 删除 `modules/auth/` 与 `state.json`
3. 数据目录 `data/auth/` 默认保留；只有请求 `purge=true` 且通过二次确认令牌才删除
4. 卸载后状态回到 `NOT_INSTALLED`

### 7.5 重启对账

Portal 启动时读取 `state.json`：若为 `ENABLED`，等待模块停服间隔后重新拉起并探活。
若 jar 丢失则保留启用状态并记录告警。已启用时拒绝受保护请求，等待运维人员重新安装并启用。

## 8. Portal 鉴权接入

`AuthGate` 仅在「已安装 + 已启用」时生效：

- 放行：
  - 静态资源、SPA 入口、`/api/health`
  - `/api/auth/status`、`/api/auth/login`、`/api/auth/refresh`、`/api/auth/logout`
  - `/api/deploy/**`、`/api/admin/**`（自带部署令牌 + CIDR，作为恢复通道，防锁死）
- 拦截：
  - 其余 `/api/**`：要求有效 `moeshelf_auth`
  - `StreamProxyController` 与 `StreamWsBridge` 握手：在观看租约校验之外增加会话校验
- CSRF：已启用登录时，所有非 GET 的 `/api/**`（除上面放行项）要求 `X-MoeShelf-CSRF: 1`；
  浏览器 `Origin`/`Referer` 存在时必须同源
- 模块启用但进程不可用时：受保护接口返回 503（fail-closed），
  `/api/admin/auth-module/*` 仍可用部署令牌启用/禁用/修复
- 与 `WriteSecurity` 的关系：登录启用后由会话承担写保护，`MOESHELF_WRITE_TOKEN` 只在未启用登录时生效；
  两种模式不叠加，文档写清

新增设置项：

- `authModuleEnabled`：服务端启用意图，归入 `ADMIN_KEYS`，普通 `/api/settings` 写入拒绝；
  `/api/settings` 只读回布尔值与状态供前端渲染
- 模块安装版本、端口、密钥、令牌存 `modules/auth/state.json`，不进 H2 `setting` 表

## 9. 前端改造

### 9.1 登录与路由

- `/login` 根据状态只展示一个界面。无账号时直接初始化管理员，已有账号时只展示登录表单，
  服务不可用时仅提示故障并允许重试。初始化需要部署令牌和允许网段，登录页不提供模块管理。
- 路由守卫：启动时查 `/api/auth/status`；启用且未登录时跳到 `/login?next=<原路径>`；
  已登录访问 `/login` 跳回首页
- `api.js`：统一处理 401 → 可尝试一次 `/api/auth/refresh`，失败清状态跳 `/login`；
  非 GET 自动带 `X-MoeShelf-CSRF: 1`
- 顶栏与移动端 Tab 显示当前用户名与「退出」

### 9.2 后台管理与设置页的「登录模块」区块（`AuthModulePanel.vue`）

- 后台解锁后复用已验证的部署令牌。设置页保留独立的令牌验证，供手机使用。
- 展示状态：未安装 / 已安装未启用 / 运行中（带版本、端口）/ 异常
- 按钮：安装、启用、禁用、卸载（卸载与清除数据需二次确认）
- 启用成功后跳转到 `/login`，保留原页面路径
- 操作期间显示实时日志，失败给出日志尾部与排查提示
- Windows 下显示「暂不支持，Linux 先行」，隐藏操作按钮

### 9.3 后台管理「用户管理」区块（`AdminView.vue`）

- 列表：唯一 ID、用户名、角色、状态、创建时间、最近登录
- 操作：创建账号、禁用/启用、重置密码、删除（均需确认）
- 仅管理员角色可访问

### 9.4 文案与样式

- 所有新文案走 `t()`，同步补
  `portal/src/main/resources/i18n/{en,ja,zh-CN,zh-TW}.json`
- 只用主题变量与全局 `.btn` 体系，过 `npm run check:theme`

## 10. 发布与打包

- 单独运行 `bash deploy/release.sh --auth-only` 生成 `auth/target/moeshelf-auth-<version>.tar.gz`，
  里面包含独立 jar 和清单。可将压缩包放到服务器 `lib/auth/`，或解压至 `lib/auth/<version>/`，
  或在后台管理填写服务器上的包路径由门户校验后移入。
- 仓库目录 `auth/` 为独立 Maven 项目；`auth/pom.xml` 的 `<version>` 使用 `${revision}`，
  构建时由 `deploy/release.sh` 从 `portal/pom.xml` 读取版本并传入 `-Drevision=<version>`，
  保持版本号唯一来源不变
- `release.sh` 构建 `moeshelf-auth-<version>.jar` 并上传为同一 Release 资产；
  `release-manifest.json` 增加：
  ```json
  "modules": {
    "auth": {
      "version": "<version>",
      "file": "moeshelf-auth-<version>.jar",
      "sha256": "<hex>"
    }
  }
  ```
- Portal 下载模块 jar 复用现有元件仓库/发布源地址与镜像链逻辑；离线本机构建需确认
  `spring-security-crypto` 等新增依赖在本地仓库或 Nexus 可用，否则改用 JDK 自带 PBKDF2 先行，不阻塞
- 新增依赖登记 `THIRD-PARTY-NOTICES.md` 与 `licenses/`
- 更新文档：`docs/CONFIGURATION.md`（环境变量与模块目录）、`README.md`（架构与功能）、
  `AGENTS.md`（模块目录与构建）、`CHANGELOG.md`
- 前端产物仍由 `npm run build` 生成，不入库

## 11. 安全约束

- 模块只绑 `127.0.0.1`；模块令牌与签名密钥 0600，不写日志、不进接口响应
- 日志脱敏：密码、Cookie、令牌、Authorization 一律不落日志
- 密码哈希使用强算法与随机盐
- 登录/修改密码/启停模块写审计日志（来源地址、动作、时间；不含凭据）
- Cookie 严禁被前端 JS 读取；主题 Cookie 等既有逻辑不受影响
- 部署接口的令牌 + CIDR 体系保持不变，作为登录模块故障时的恢复通道

## 12. 测试与验收

后端（`cd portal && mvn test`）：

- 模块生命周期状态机：安装校验失败、启停幂等、重启对账、卸载保留/清除数据
- 子进程异常退出、探活超时、端口占用
- `AuthGate`：放行清单、未登录 401、登录后通过、模块故障 fail-closed、部署令牌通道可用、CSRF 校验
- 令牌验签：篡改、过期、轮换密钥后失效
- 记住我：刷新轮换、重复使用撤销整族、退出失效
- 串流代理与 WebSocket 握手的会话校验

模块（`cd auth && mvn test`）：

- 创建用户、唯一 ID 生成、用户名唯一、密码哈希
- 仅管理员可创建/禁用/重置；首位管理员 bootstrap 只能执行一次
- 登录限流与统一错误文案
- 会话撤销、禁用用户立即失效

前端（`cd portal/frontend && npm test && npm run check:theme`）：

- 路由守卫、401 刷新重试、登录/登出流程、配置页状态按钮与用户管理交互

手工验收（Linux 测试机）：

1. 未安装模块：Portal 正常运行，无 auth 进程，页面不显示登录
2. 安装 → 启用 → 初始化管理员 → 登录 → 勾选记住我 → 重启浏览器仍登录
3. 禁用模块：受保护接口恢复为无登录模式；重新启用后旧 Cookie 失效
4. 卸载：进程与 jar 删除，数据默认保留；`purge` 后数据删除且需二次确认
5. 停掉模块进程：页面显示服务不可用（503），用部署令牌通过管理 API 禁用或恢复
6. 管理员创建第二个账号，两个账号看到同一游戏库

## 13. 实施阶段

1. `auth/` 模块骨架与内部接口、数据模型、单测
2. `release.sh` 与 `release-manifest.json` 增加模块产物
3. Portal `AuthModuleService` 生命周期与配置/管理接口
4. Portal `AuthGate`、Cookie、CSRF、串流/WS 校验、`AuthController`
5. 前端登录页、守卫、用户菜单、配置页区块、后台用户管理、i18n
6. 文档、依赖登记、Linux 测试机端到端验收

## 14. 回滚

- 运行期回滚：配置页「禁用」即可立即关闭登录校验（保留数据与 jar）
- 代码回滚：模块为可选模块，未安装时 Portal 行为与原版一致，回退 Portal jar 不影响数据
- 发布回退：`release-manifest.json` 缺少 `modules.auth` 时 Portal 视为模块不可安装并提示版本不匹配
