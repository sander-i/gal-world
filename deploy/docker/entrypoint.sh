#!/usr/bin/env bash
# SPDX-License-Identifier: MIT
# Copyright (c) 2026 sander
#
# 容器入口：准备目录、拉起已安装的 PulseAudio 守护（容器重启后不会自动恢复），
# 然后直接以前台进程运行 Portal。不使用 systemd / sudo。
set -euo pipefail

ROOT="${MOESHELF_ROOT:-/data}"
export MOESHELF_ROOT="$ROOT"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-$ROOT/data/run}"

mkdir -p "$ROOT/games" "$ROOT/data/logs" "$XDG_RUNTIME_DIR/pulse"

# PulseAudio 由页面「一键部署」的 ct.pulse 步骤安装脚本；
# 容器重启后进程没了但脚本还在，这里自动拉起，失败不阻塞门户。
if [[ -x "$ROOT/bin/pulse-daemon.sh" ]] && command -v pactl >/dev/null 2>&1; then
  if ! pactl info >/dev/null 2>&1; then
    setsid nohup "$ROOT/bin/pulse-daemon.sh" \
      >> "$ROOT/data/logs/pulse.log" 2>&1 < /dev/null &
    for _ in $(seq 1 20); do
      pactl info >/dev/null 2>&1 && break
      sleep 0.5
    done
  fi
fi

# shellcheck disable=SC2086
exec java ${JAVA_OPTS:--Xms128m -Xmx512m} -Dfile.encoding=UTF-8 -jar /app/moeshelf-portal.jar
