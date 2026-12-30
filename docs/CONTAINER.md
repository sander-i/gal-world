# 容器部署

MoeShelf 支持两种部署形态：

| 形态 | 判定 | 部署方式 |
|---|---|---|
| **宿主机直装（HOST）** | 非容器 Linux（或显式覆盖） | 页面一键部署通过 `moeshelf-sudo` 提权，用 `systemd --user` 管理 PulseAudio 与游戏会话 |
| **容器内（CONTAINER）** | 检测到 Docker / Podman / containerd / Kubernetes | 一键部署直接在容器内以容器权限执行，不需要 `sudo`、`systemd`、`modprobe`；Portal 直接以子进程启动 `run-game.sh` |

非 Linux（Windows）始终按 HOST 处理。

## 运行形态判定

Portal 每次请求时自动探测，不缓存：

1. 环境变量 `MOESHELF_DEPLOY_MODE` 优先：
   - `container` / `docker` / `podman` / `k8s` / `kubernetes` / `libpod` → `CONTAINER`
   - `host` / `native` / `systemd` / `bare-metal` / `baremetal` → `HOST`
   - 其它值忽略，回退自动检测
2. 自动检测：`/.dockerenv`、`/run/.containerenv`、Kubernetes serviceaccount 目录、`/proc/1/cgroup` 含 `docker` / `kubepods` / `containerd` / `podman` / `libpod` / `lxc` / `gvisor` / `buildkit`。

`/api/deploy/status` 与 `/api/environment` 都返回 `runtimeMode`：`HOST` 或 `CONTAINER`。管理页按该值切换步骤表、文案与提权提示。

## 容器内的一键部署

容器模式使用独立步骤表（`ct.*`），全部以当前容器用户权限直接执行（不经过 sudo）：

| 步骤 | 作用 |
|---|---|
| `ct.preflight` | 检查发行版、权限、`/dev/snd`、`snd-aloop` 与 `apt-get` |
| `ct.packages` | 安装 Xvfb / PulseAudio / i386 运行库等基础包（复用宿主机 `apt-packages` 命令） |
| `ct.wine` | 从元件仓库解压预编译 Wine 到 `<root>/.local/wine` |
| `ct.wine-wow64-deps` / `ct.wine-wow64` | 可选：源码构建 wow64 Wine 到 `<root>/.local/wine11` |
| `ct.python-venv` / `ct.selkies` | 创建 venv 并安装 Selkies wheel |
| `ct.scripts` | 把运行脚本与门户运维脚本写入 `<root>/bin`，不写 systemd 单元 |
| `ct.pulse` | 以普通进程启动 `pulse-daemon.sh`，`XDG_RUNTIME_DIR=<root>/data/run` |
| `ct.selfcheck` | 检查 Xvfb / Wine / PulseAudio / Selkies / `/dev/snd` / `snd-aloop` |
| `ct.uninstall` | 停止会话与 PulseAudio，删除 Wine / venv / 运行时脚本 / 元件缓存 / PulseAudio 配置；保留门户本体的运维脚本、游戏、存档与容器基础包 |

容器会话由 `LinuxProcessSessionManager` 管理：启动时读取 `<root>/data/sessions/<id>.pid`，用
`ProcessHandle` 与 `/proc/<pid>/environ` 中的 `MOESHELF_SESSION_GAME=<id>` 标记判定存活，
停止时先 SIGTERM 并等待 25 秒再强制结束。宿主机模式仍由 `SystemdSessionManager` 调用
`systemctl --user`。

## 环境要求

- 基础镜像：**Ubuntu 24.04（noble）** 或更新（`apt-packages` 使用 `libasound2t64:i386`、
  `libgnutls30t64:i386` 等 noble 包名）；不要用 Alpine 或 22.04 以下镜像。
- 容器以 **root** 运行，且 `audio` 组存在、root 属于 `audio` 组（`deploy/docker/Dockerfile` 已处理）。
- 宿主机加载 `snd-aloop`：`sudo modprobe snd-aloop`；开机自动加载可写
  `/etc/modules-load.d/moeshelf-snd-aloop.conf`（内容 `snd-aloop`，每行一张卡会占 8 个 slot）。
- 容器挂载 `/dev/snd`，并能看到 `/proc/asound/cards`。
- 放置数据的目录挂到 `/data`（容器内 `MOESHELF_ROOT=/data`）。
- Portal 端口默认 `8088`（或按需设置 `MOESHELF_PORTAL_PORT`）。

`snd-aloop` 是宿主机内核模块，容器内无法 `modprobe`；未加载时 `ct.preflight`、`ct.selfcheck`
与音频都会报未加载，游戏可启动但无声。

## 构建与运行

先在仓库根目录构建前端与 jar（`portal/src/main/resources/static` 是构建产物，不入库）：

```bash
(cd portal/frontend && npm ci && npm run build)
(cd portal && mvn -DskipTests package)
```

### 使用 compose

```bash
cd deploy/docker
docker compose up -d --build
```

Compose 示例挂载 `./data:/data` 与 `/dev/snd:/dev/snd`，映射 `8088:8088`。
首次启动后在管理页「一键部署」执行容器步骤（需要先在环境变量或挂载配置里给出元件仓库地址）。

### 直接 docker run

```bash
docker build -f deploy/docker/Dockerfile -t moeshelf:local .
docker run -d --name moeshelf --restart unless-stopped \
  -p 8088:8088 \
  --device /dev/snd:/dev/snd \
  -v /srv/moeshelf:/data \
  -e MOESHELF_ROOT=/data \
  -e MOESHELF_ARTIFACT_NEXUS=http://your-nexus:8081/repository/moeshelf-artifacts \
  moeshelf:local
```

## 从旧 NAS 容器迁移

旧 NAS 容器（`eclipse-temurin:17-jre-alpine`，挂载 `/srv/data/galworld -> /home/claude/galworld`、
`-e GALWORLD_ROOT=/home/claude/galworld`、端口 `18088`）不满足容器模式要求：

- Alpine 没有 `apt-get` / `dpkg` / `sudo` / `systemd`，无法运行一键部署步骤。
- 镜像内没有 `audio` 组与挂载 `/dev/snd`；`snd-aloop` 也需要宿主机加载。

迁移步骤：保留原数据目录（游戏、`data/`、证书）不动，用新镜像启动新容器并挂载到 `/data`：
停旧容器前先备份数据；若沿用旧环境变量，请改为 `MOESHELF_ROOT=/data`（或把旧数据挂到 `/data`）。
新容器首次启动后打开管理页，运行「一键部署」安装容器内运行时；旧容器仍保留作回退，确认新容器
可启动游戏后再移除。

## 与宿主机模式的差异

- 没有 `sudo`、`systemd`、`loginctl`、`modprobe` 步骤；容器卸载不会移除基础包与基础镜像。
- `JdkDriftWatchdog` 在容器模式跳过（容器内不运行 unattended-upgrades）。
- 环境探测的 systemd 事实在容器模式省略，改为显示运行模式、容器用户、`/dev/snd`、`snd-aloop` 与 Python venv。
- 容器自更新建议通过重建镜像完成；如需页面更新，确认更新器写入路径与容器内 jar 一致后再启用。
- 容器内 Selkies 仍只监听 `127.0.0.1`，由同一容器内的 Portal 反向代理，无需额外暴露串流端口。
