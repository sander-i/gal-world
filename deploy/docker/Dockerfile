# SPDX-License-Identifier: MIT
# Copyright (c) 2026 sander
#
# MoeShelf 容器镜像：门户 + 完整串流运行时。
# 运行时组件（Xvfb / Wine / Selkies / PulseAudio）由页面「一键部署」在容器内安装，
# 镜像只负责基础系统、JDK 与入口进程。
#
# 构建前先在仓库根目录构建 portal jar：
#   (cd portal/frontend && npm ci && npm run build)
#   (cd portal && mvn -DskipTests package)
# 然后：
#   docker build -f deploy/docker/Dockerfile -t moeshelf:local .
#
# 注意：apt-packages 步骤使用 Ubuntu 24.04 的 t64 包名（libasound2t64 等），
# 基础镜像必须选 noble 或更高版本，不要换回 jammy / alpine。

FROM eclipse-temurin:17-jre-noble

# 基本工具：apt/dpkg 由基础镜像提供；procps 供 pkill/pgrep，util-linux 供 setsid，
# login 供 sg（run-game.sh / pulse-daemon.sh 补 audio 组时需要），curl 供元件下载脚本。
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      ca-certificates curl login passwd procps tar util-linux xz-utils \
 && rm -rf /var/lib/apt/lists/* \
 && (getent group audio >/dev/null || groupadd -r -g 29 audio) \
 && usermod -aG audio root

ENV MOESHELF_ROOT=/data \
    MOESHELF_PORTAL_PORT=8088 \
    XDG_RUNTIME_DIR=/data/data/run

RUN mkdir -p /app /data/games /data/data/run /data/data/logs

COPY deploy/docker/entrypoint.sh /usr/local/bin/moeshelf-entrypoint
RUN chmod +x /usr/local/bin/moeshelf-entrypoint

COPY portal/target/moeshelf-portal-*.jar /app/moeshelf-portal.jar

VOLUME ["/data"]
EXPOSE 8088 8443

ENTRYPOINT ["/usr/local/bin/moeshelf-entrypoint"]
