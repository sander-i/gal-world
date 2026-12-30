# 配置参考

完整配置项见 `portal/src/main/resources/application.yml`；设置页 / 管理页修改的值存在 H2 `setting` 表。

## 环境变量

| 变量 | 默认 | 说明 |
|---|---|---|
| `MOESHELF_ROOT` | `~/moeshelf` | 安装根目录（games / data / lib） |
| `MOESHELF_PORTAL_PORT` | `8088` | 门户端口 |
| `MOESHELF_TLS` | `false` | 是否启用 HTTPS；`deploy.sh` 默认设为 `true` |
| `MOESHELF_KEYSTORE` | 空 | PKCS12 证书路径 |
| `MOESHELF_KEYSTORE_PASSWORD` | `changeit` | 证书密码；生产环境必须覆盖 |
| `MOESHELF_KEY_ALIAS` | `moeshelf` | 证书别名 |
| `MOESHELF_STREAM_URL` | 空 | Windows 下固定的 Moonlight Web 串流地址 |
| `MOESHELF_WRITE_TOKEN` | 空 | 未启用登录模块时的写接口令牌，留空不校验 |
| `MOESHELF_VIEW_LEASE_ENFORCE` | `true` | 串流代理与 WebSocket 是否校验观看租约；`false` 回滚到只在游玩页拦 |
| `MOESHELF_DEPLOY_TOKEN` | 空 | 部署 / 后台令牌，留空时随机生成并保存在 `data/deploy-token` |
| `MOESHELF_DEPLOY_CIDRS` | `127.0.0.1/32,192.168.0.0/16,10.0.0.0/8` | 部署接口允许的网段 |
| `MOESHELF_DEPLOY_ALLOW_SUDO_PASSWORD` | `false` | 是否允许页面输入 sudo 密码 |
| `MOESHELF_DEPLOY_MODE` | 自动检测 | 运行形态：`host` 或 `container`；容器标记自动识别，非法值回退自动检测 |
| `MOESHELF_UPDATE_ENABLED` | `true` | 是否允许远程更新 |
| `MOESHELF_UPDATE_ALLOW_OVERRIDE` | `false` | 管理页允许指定 tag / 版本覆盖更新（含降级） |
| `MOESHELF_UPDATE_API_BASE` | `https://api.github.com/repos` | 更新源发布接口根地址 |
| `MOESHELF_UPDATE_REPO` | `sander-i/moeshelf` | 更新源仓库路径 `owner/repo` |
| `MOESHELF_UPDATE_WEB_BASE` | `https://github.com` | 更新源仓库网页根地址 |
| `MOESHELF_UPDATE_TOKEN` | 空 | 私有仓库 / 镜像的只读令牌；Linux 更新器也可读 `~/.config/moeshelf-update.env` |
| `MOESHELF_ARTIFACT_NEXUS` | 本机 Nexus | 一键部署元件下载源 |
| `MOESHELF_ARTIFACT_MIRRORS` | `https://gh-proxy.com,https://ghfast.top` | 元件下载镜像前缀，逗号分隔；置空只走 Nexus |
| `MOESHELF_ARTIFACT_USER` / `MOESHELF_ARTIFACT_PASS` | 空 | 元件仓库账号；留空匿名读取 |
| `MOESHELF_ARTIFACT_CANDIDATES` | 空 | 元件仓库候选地址，逗号分隔 |

凭据文件（均为 0600，由 systemd `EnvironmentFile` 读取）：

| 文件 | 内容 |
|---|---|
| `~/.config/moeshelf/artifacts.env` | 元件仓库账号密码 |
| `~/.config/moeshelf/creds.env` | `MOESHELF_KEYSTORE_PASSWORD=` 等证书口令 |
| `~/.config/moeshelf-update.env` | `GITEE_TOKEN=` 或 `UPDATE_TOKEN=` 更新只读令牌 |

## 旧版名称兼容与迁移

旧版名称（`gal-world-portal`）升级到 MoeShelf 时：

- 环境变量继续识别旧前缀 `GALWORLD_*` 作为回退，新建的 `MOESHELF_*` 优先。
- 在仓库目录重新执行新版 `deploy.sh` 或 Windows `install.ps1` 会完成迁移：停用/删除旧
  systemd 单元或计划任务、旧防火墙规则，将 `~/galworld` 搬到 `~/moeshelf`，重命名旧
  `gal-world-portal.jar`、`gal-world.mv.db`、`galworld.p12` 与 `~/.config/galworld*`，
  重写 `games/*/game.env` 里的旧根路径，并把证书别名 `galworld` 改为 `moeshelf`。
- 只替换 jar 直接启动时，旧默认根目录会被回退使用，旧 `gal-world.mv.db` 会原地改名；
  旧单元模板与路径的完整迁移仍建议重跑部署脚本。
- 浏览器会迁移旧存储键 `galworld.*`（localStorage / sessionStorage）和旧 Cookie、自定义请求头；
  旧 PulseAudio 前缀 `gal_*` 不迁移，重启后的新会话使用 `moeshelf_*`。
- 旧版 0.1.0 内置更新器只识别 `gal-world-portal-*.jar` 资产，新 Release 不再发布旧资产名。
  旧安装需先获取并执行新版 `deploy.sh` / `install.ps1`，或手工下载新版 jar 替换后重启一次。

## 登录模块（Linux）

用部署令牌解锁「后台管理 → 登录模块」，选择安装来源，先点「安装」，再点「启用」。
安装后默认不启动。手机上可从「设置 → 登录模块」进入。Windows 仅显示状态。
已安装后可勾选「覆盖安装」替换 jar；启用中的模块会先校验新包，再停止并重新启用，保持启用状态。
「刷新状态」会重新读取 `state.json` 并探活已启用模块；安装和卸载完成后页面也会即时刷新状态。

**在线安装**选择「远程发布源」，使用当前 Portal 版本对应的 Release，发布源由 `MOESHELF_UPDATE_*` 配置决定。
下载 jar 失败时回退到元件仓库和镜像。

**本地安装**选择「指定路径」或「提供包路径」。在构建机的仓库根目录执行
`bash deploy/release.sh --auth-only` 生成 `auth/target/moeshelf-auth-<version>.tar.gz`。
此命令使用 JDK 17 和 Maven，只构建登录模块，版本读取自 `portal/pom.xml`。
请将 `<version>` 替换成文件名中的版本号。只使用可信来源的包，限制 `lib/auth/` 的写权限。

- **指定路径**：将 `.tar.gz` 直接放到 `$root/lib/auth/moeshelf-auth-<version>.tar.gz`，或用门户服务账号解压到 `$root/lib/auth/`：

```bash
root="${MOESHELF_ROOT:-$HOME/moeshelf}"
mkdir -p "$root/lib/auth"
tar -xzf "moeshelf-auth-<version>.tar.gz" -C "$root/lib/auth"
```

  Portal 优先读取 `lib/auth/moeshelf-auth-<version>.tar.gz`，否则读取 `lib/auth/<version>/` 中的
  `release-manifest.json` 与 `moeshelf-auth-<version>.jar`。本地包存在但校验失败时会停止安装，不会回退在线源。
- **提供包路径**：填写服务器上可读取的 `.tar.gz` 绝对路径。Portal 校验通过后移动到
  `$root/lib/auth/moeshelf-auth-<version>.tar.gz` 再安装，并删除原路径文件；若原文件已变化或无法删除，
  页面会提示手动检查。

所有来源都校验清单版本、`modules.auth.version/file/sha256`、归档内仅允许预期的两个文件，以及 jar 的
SHA-256、`Implementation-Version` 和 `Start-Class`。未勾选「覆盖安装」时不会替换已安装模块，返回 409。
卸载不删除 `lib/auth/` 中的离线包。`POST /api/admin/auth-module/install` 请求体可带
`{"source":"remote|local|path","packagePath":"...","overwrite":true}`；
`POST /api/admin/auth-module/refresh` 重新读取状态并探活已启用模块。

启用后若没有账号，页面直接显示首位管理员的初始化表单。同一标签页会沿用刚验证的部署令牌，
从其他浏览器打开时需输入部署令牌。初始化仍受部署令牌和来源网段限制，只允许在账号数为零时执行。
已有账号时只显示登录表单。后续由管理员在「后台管理 → 用户管理」创建账号。
用户名为 3–32 位英文字母、数字、下划线或连字符，忽略大小写。密码至少 8 个字符，
BCrypt 输入上限为 72 个 UTF-8 字节。管理员可以重置初始管理员的密码，不能禁用或删除该账号。
旧库首次升级时按创建时间标记最早的管理员，同秒创建时按 H2 行号确定先后。
账号重置密码、变更角色、禁用或删除后，该账号的登录会话失效。升级时需要同步更新 Portal 和登录模块。

账号共享游戏库和游戏配置。设置页的个人偏好按账号 ID 保存，运维设置仍对整站生效。
同一浏览器的主题、语言和列表密度等本地偏好也按账号区分。游戏空闲停止使用启动账号的设置。

每个账号初次启动某个游戏时，门户从导入时留存的原始备份创建一份独立初始存档。
如果导入后改过存档路径，门户只提取原始备份中与当前选项匹配的文件。
原始备份损坏时，门户会中止启动，修好备份后可重试。
没有原始备份时从空白进度开始，具体文件由游戏生成。未启用登录时的旧进度和手动备份单独保留。
同一游戏同时只允许一个账号游玩。关闭游戏后，门户保存该账号进度并放回未登录模式的存档。
游戏自行退出时由后台检查或下次启动完成此步骤。重新创建同名账号会分配新的 ID。

存档隔离覆盖游戏目录内的 `savedata_cn`、`savedata_jp`、`savedata`、`save`，或管理员在
「存档管理与切换 → 手动选择」指定的相对路径。首次游玩前请确认游戏实际读写的位置，
包括嵌套目录和独立文件。未纳入管理的文件、游戏目录外的存档和注册表数据不在隔离范围内。
备份整站前请停止所有游戏，并保留 `data/saves/`、`data/backups/saves/`、游戏目录和账号数据库。

| 相对 `MOESHELF_ROOT` 的路径 | 权限 | 用途 |
|---|---|---|
| `modules/auth/auth.jar` | 0644 | 经校验的模块 |
| `modules/auth/state.json` | 0600 | 状态、安装版本、端口、模块令牌及签名密钥，勿分享或提交 |
| `data/auth/` | 0700 | 独立 H2 账号、会话和记住我令牌摘要 |
| `data/saves/<游戏 ID>/<账号 ID>/` | 仅服务账号访问 | 个人进度、备份、当前存档标记 |
| `data/logs/auth-module.log` | 0640 | 子进程输出 |

Portal 使用自身 JDK 托管仅监听 `127.0.0.1` 的子进程。端口自动选择，
`MOESHELF_AUTH_TOKEN` 和 `MOESHELF_AUTH_SIGNING` 只由 Portal 注入子进程，无须手工配置。
`authModuleEnabled` 是运维设置，仅通过模块操作修改。重启时按状态文件恢复，
已启用的模块若丢失 jar 或状态文件损坏，门户拒绝受保护请求。缺少 jar 时用管理 API
依次执行 `POST /api/admin/auth-module/install` 和 `POST /api/admin/auth-module/enable`。

- 启用后使用 HttpOnly、SameSite=Lax 会话 Cookie，在 HTTPS 下附加 Secure。访问令牌 2 小时过期，
  勾选「记住我」后可使用 30 天的轮换令牌续期。重复使用旧令牌会使该次登录的全部令牌失效。
- 会话接管 `MOESHELF_WRITE_TOKEN` 的保护职责。受保护的写请求须携带 `X-MoeShelf-CSRF: 1`，
  浏览器发送的 Origin 和 Referer 必须同源。反代须保留外部主机名、协议和端口，只信任受控代理的转发头。
  串流 HTTP 和 WebSocket 握手还会独立验证观看租约。
- 模块启用但不可用时，受保护接口返回 503，登录页只显示故障提示和重试按钮。
  运维人员可从允许网段携带 `X-MoeShelf-Deploy-Token` 请求 `GET /api/admin/auth-module` 检查状态，
  用 `POST /api/admin/auth-module/enable` 重试启动，或用 `POST /api/admin/auth-module/disable` 禁用。
  用户管理 API 也接受该恢复凭据。登录账号本身不会授予部署权限。
- 禁用后进程停止、密钥轮换，原来的写令牌规则恢复。若未配置写令牌，停用登录会开放写操作。
  卸载默认保留账号数据，选择同时清除数据并通过二次确认才会删除 `data/auth/`。
  二次确认令牌 90 秒内有效，仅限同一来源地址与清除选项使用一次。

## 必须 HTTPS

游玩页用 iframe 内嵌 Selkies，Selkies 客户端使用 WebCodecs，要求
`window.isSecureContext === true`。HTTP 父页面里嵌 HTTPS iframe 仍判为非安全上下文。

## 国际化与语言包

界面与后端异常文案共用同一套语言包，键是**中文原文**，缺键时回退到原文，
所以漏翻译只会显示中文，不会出现空白或键名。

### 内置语言

随 jar 分发四套：`en`（默认）、`zh-CN`、`zh-TW`、`ja`。
源文件在 `portal/src/main/resources/i18n/<id>.json`。

### 新增语言（不改代码）

三种方式，都无需重启：

1. 把语言包文件放进 `<MOESHELF_ROOT>/data/i18n/`；
2. 「后台管理 → 语言包」上传文件；
3. 「后台管理 → 语言包」填地址，由服务器拉取（见下面的「从地址安装」）。

三种都支持下面的通用格式，按扩展名自动识别。

```json
{
  "id": "ko",
  "name": "한국어",
  "messages": {
    "设置": "설정",
    "没有这个游戏: {0}": "게임이 없습니다: {0}"
  }
}
```

- `id` 决定文件名，只能用字母数字与连字符（2–16 位）
- `messages` 的键必须与源码里的中文原文逐字一致（含空格、标点、`{0}` 占位符）
- 占位符编号必须与原文一致，否则运行时会显示原始 `{n}`
- 外部包**整体替换**同 id 的内置包，不是逐键合并；没提供的键回退中文原文

删除外部包会恢复内置版本（如有），内置语言本身不可删。

### 通用格式支持

| 格式 | 扩展名 | 键的来源 | 需要 keyMap |
|---|---|---|---|
| 本项目 JSON | `.json` | `messages` 的键（中文原文） | 否 |
| gettext | `.po` / `.pot` | `msgid` 即中文原文 | 否 |
| XLIFF 1.2 | `.xlf` / `.xliff` | `<source>` 即中文原文 | 否 |
| CSV / TSV | `.csv` / `.tsv` | 两列「原文,译文」；表头含 `source` 时按表头定位 | 否 |
| Java properties | `.properties` | 符号键 | 是 |
| Android | `.xml` | `<string name>` 符号键 | 是 |
| Flutter | `.arb` | 符号键 | 是 |
| Apple | `.strings` | 符号键 | 是 |
| i18next / vue-i18n | `.json`（嵌套） | 展开成 `nav.library` 符号键 | 是 |

**源文即键**的格式（.po / XLIFF / CSV）能直接导入，这是 Crowdin、Weblate、
Lokalise、Transifex 共同支持的导出格式，推荐走这条路。

**符号键**格式的键是 `nav.library` 这类符号名，与项目的中文原文键对不上，
必须提供 keyMap：

```json
{ "nav.library": "← 游戏库", "error.notFound": "Release 不存在: {0}" }
```

后台管理页有「加载源文清单」按钮，列出全部源文键，用于人工建映射表。

### 从地址安装（语言包市场）

市场里的语言包通常就是一个下载直链——Crowdin / Weblate / Transifex 的导出链接、
GitHub / Gitee raw、自建仓库的静态文件。后台管理页填地址即可，服务器拉取后
按扩展名识别格式，走与上传完全相同的导入链路。

接口形态：

```json
POST /api/admin/i18n
{ "url": "https://raw.githubusercontent.com/org/i18n/main/ko.po",
  "id": "ko", "keyMap": {} }
```

`id` 可省略，依次由 `Content-Disposition` 文件名、URL 末段推断。

**安全约束**（这是个服务端发起任意请求的接口，按 SSRF 面处理）：

- 只接受 `http` / `https`
- 解析出的地址必须是公网地址；回环、私网（10/8、172.16/12、192.168/16）、
  链路本地（169.254/16）、CGNAT（100.64/10）、保留段（0/8、192.0.0/24、
  198.18/15、240/4）、IPv6 ULA（fc00::/7）一律拒绝
- 重定向自己跟，最多 3 跳，**每一跳都重新校验**（否则公网 302 到 `127.0.0.1` 就绕过校验）
- 体积上限与上传一致（2 MB），超限即断流
- 与上传同权：需要部署令牌 + 允许网段

内网部署要从局域网拉包时，二选一：

```yaml
moeshelf:
  i18n:
    market-allow-private: true          # 全局放开地址检查
    market-allow-hosts: packs.example.com  # 或：只认清单内的主机（非空时跳过地址检查）
    market-timeout: 20s
```

`market-allow-hosts` 非空时只认清单里的主机名，此时不再做地址检查——
清单本身即运维的显式放行。

### 导出

后台管理页可按语言导出 `json` / `po` / `xliff` / `csv` / `properties`，
交给译者在对应工具里编辑后导回。导出的 PO 与 XLIFF 都能原样再导入（往返无损）。

### 导入结果的提示

导入后页面显示：导入条数、跳过条数、跳过的键示例、未翻译的键示例、
以及**占位符编号不一致**的键。最后一项最关键——译文的 `{1}` 对不上原文的 `{0}` 时，
页面上会直接显示原始占位符，所以单独列出来。占位符不一致不会导致导入失败，
其余几百条仍可用。

### 语言选择顺序

浏览器本机选择（`localStorage` 的 `moeshelf.locale`）→ `?lang=` 临时覆盖 →
浏览器 `Accept-Language` → 站点默认语言（「设置 → 界面语言」，存 `setting` 表，默认 `en`）。

后端按请求头 `X-MoeShelf-Locale` 决定异常文案语言，前端所有请求自动带上；
EventSource / 直链下载可用 `?lang=` 代替。

### 工具

| 脚本 | 用途 |
|---|---|
| `tools/i18n-chunk.py` | 从源码抽取全部键，写入 `tmp-i18n/keys.txt` |
| `tools/i18n-check.py <pack.json> [...]` | 校验缺失键、多余键、占位符不一致（第一套包作参考键集，可用 `--keys` 指定） |
| `tools/i18n-wrap.py` / `i18n-wrap-fe.py` | 把中文字面量包进 `I18n.t()` / `t()`（改代码时用） |
| `tools/i18n-e2e.py` | 起服务后验证语言接口与异常语言 |
| `tools/i18n-e2e-import.py` | 起服务后验证各格式导入、keyMap、导出往返 |
| `tools/i18n-e2e-market.py` | 起服务后验证从地址安装（市场直链） |
| `tools/i18n-audit.py [src 目录]` | 找前端漏走 `t()` 的中文（字符串与模板文本节点） |
| `tools/i18n-keydiff.js [src 目录] [包.json]` | 比对前端 `t()` 用到的键与语言包键集，报缺失/多余 |

`i18n-extract*.py` / `i18n-keys.py` / `i18n-fixkey.py` 是抽取与改键的辅助脚本，
功能已被 `i18n-chunk.py` 覆盖，保留作参考。

