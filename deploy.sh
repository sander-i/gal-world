#!/usr/bin/env bash
# SPDX-License-Identifier: MIT
# Copyright (c) 2026 sander

# MoeShelf Portal —— Linux 一键引导脚本
#
# 一次准备基础环境：系统依赖 → JDK → 目录 → jar → 自签证书 → systemd 用户单元 → linger →
# 防火墙 → 健康检查。中间的 Wine / Selkies / Sunshine / 音频链等一律走页面「一键部署」，不在这里做。
#
# 用法:
#   ./deploy.sh [--jar <path>] [--root ~/moeshelf] [--port 8088]
#               [--no-tls] [--skip-cert] [--force-cert] [--skip-deps] [--allow-sudo-password]
#               [--token <部署令牌>] [--no-sudoers]
#               [--artifact-nexus <url> --artifact-user <u> --artifact-pass <p>]
#               [--artifact-pass-file <path>]
#
# 环境变量:
#   MOESHELF_ROOT       安装根目录（默认 ~/moeshelf）
#   MOESHELF_UNIT       systemd 单元名（默认 moeshelf-portal）
#   MOESHELF_CERT_PASS  p12 密码（默认 changeit；写入 ~/.config/moeshelf/creds.env，由单元 EnvironmentFile 读取）
#   MOESHELF_DEPLOY_TOKEN  固定部署令牌；不传则沿用单元里已有的，没有就随机生成一个写进单元
#   MOESHELF_ARTIFACT_NEXUS / _USER / _PASS  元件仓库地址与只读账号（可选）
#   MOESHELF_ARTIFACT_PASS_FILE  从文件读取元件仓库密码（避免出现在命令行与 ps 里）
#   MOESHELF_ARTIFACT_CANDIDATES  未指定仓库地址时依次探测的候选（逗号分隔，默认见下）
#   MOESHELF_DEPLOY_ALLOW_SUDO_PASSWORD      页面是否允许输入 sudo 密码（默认 false）
#
# 提权：脚本会把固定入口 /usr/local/sbin/moeshelf-sudo 与对应的 sudoers 白名单装好，
# 之后后台「一键部署」不再需要 sudo 密码；--no-sudoers 可跳过这一步。
# 元件账号写在 ~/.config/moeshelf/artifacts.env（0600），之后的运行不必再传。
#
# 幂等：重复执行只会替换 jar、按需重建证书、重启服务。

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="${MOESHELF_ROOT:-${GALWORLD_ROOT:-$HOME/moeshelf}}"
UNIT="${MOESHELF_UNIT:-${GALWORLD_UNIT:-moeshelf-portal}}"
PORT=8088
TLS=1
SKIP_CERT=0
FORCE_CERT=0
SKIP_DEPS=0
JAR_ARG=""
if [[ -n "${MOESHELF_CERT_PASS:-${GALWORLD_CERT_PASS:-}}" ]]; then
  CERT_PASS="${MOESHELF_CERT_PASS:-${GALWORLD_CERT_PASS:-}}"
  CERT_PASS_SPECIFIED=1
else
  CERT_PASS="changeit"
  CERT_PASS_SPECIFIED=0
fi
DEPLOY_TOKEN="${MOESHELF_DEPLOY_TOKEN:-${GALWORLD_DEPLOY_TOKEN:-}}"
TOKEN_ORIGIN=""   # 指定 / 沿用 / 生成
ARTIFACT_NEXUS="${MOESHELF_ARTIFACT_NEXUS:-${GALWORLD_ARTIFACT_NEXUS:-}}"
ARTIFACT_USER="${MOESHELF_ARTIFACT_USER:-${GALWORLD_ARTIFACT_USER:-}}"
ARTIFACT_PASS="${MOESHELF_ARTIFACT_PASS:-${GALWORLD_ARTIFACT_PASS:-}}"
ARTIFACT_PASS_FILE="${MOESHELF_ARTIFACT_PASS_FILE:-${GALWORLD_ARTIFACT_PASS_FILE:-}}"
NO_SUDOERS=0
# 未显式给仓库地址时只探测本机；实际部署用 MOESHELF_ARTIFACT_CANDIDATES 指定。
ARTIFACT_CANDIDATES="${MOESHELF_ARTIFACT_CANDIDATES:-${GALWORLD_ARTIFACT_CANDIDATES:-http://127.0.0.1:8081/repository/moeshelf-artifacts}}"
ALLOW_SUDO_PASSWORD="${MOESHELF_DEPLOY_ALLOW_SUDO_PASSWORD:-${GALWORLD_DEPLOY_ALLOW_SUDO_PASSWORD:-false}}"

say()  { printf '\n== %s\n' "$*"; }
fail() { printf '\n!! %s\n' "$*" >&2; exit 1; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    --jar)        JAR_ARG="${2:?--jar 需要路径}"; shift 2 ;;
    --root)       ROOT="${2:?--root 需要路径}"; shift 2 ;;
    --port)       PORT="${2:?--port 需要端口}"; shift 2 ;;
    --no-tls)     TLS=0; shift ;;
    --skip-cert)  SKIP_CERT=1; shift ;;
    --force-cert) FORCE_CERT=1; shift ;;
    --skip-deps)  SKIP_DEPS=1; shift ;;
    --allow-sudo-password) ALLOW_SUDO_PASSWORD=true; shift ;;
    --token)      DEPLOY_TOKEN="${2:?--token 需要令牌}"; shift 2 ;;
    --no-sudoers) NO_SUDOERS=1; shift ;;
    --artifact-pass-file) ARTIFACT_PASS_FILE="${2:?--artifact-pass-file 需要路径}"; shift 2 ;;
    --artifact-nexus)  ARTIFACT_NEXUS="${2:?--artifact-nexus 需要 URL}"; shift 2 ;;
    --artifact-user)   ARTIFACT_USER="${2:?--artifact-user 需要账号}"; shift 2 ;;
    --artifact-pass)   ARTIFACT_PASS="${2:?--artifact-pass 需要密码}"; shift 2 ;;
    -h|--help)    sed -n '2,/^set -euo pipefail$/p' "$0" | sed '$d'; exit 0 ;;
    *)            fail "未知参数: $1" ;;
  esac
done

# ---------- 旧版安装迁移（GALWORLD_* / ~/galworld / gal-world 文件） ----------
# 先停旧单元再搬根目录，避免旧门户进程继续写旧路径下的 H2。
migrate_legacy_install() {
  local unit_dir="$HOME/.config/systemd/user"
  local old_unit="${GALWORLD_UNIT:-galworld-portal}"

  if command -v systemctl >/dev/null 2>&1; then
    if [[ "$old_unit" != "$UNIT" ]]; then
      systemctl --user stop "$old_unit.service" 2>/dev/null || true
      systemctl --user disable "$old_unit.service" 2>/dev/null || true
    fi
    if [[ -f "$unit_dir/galworld-pulse.service" ]]; then
      systemctl --user stop galworld-pulse.service 2>/dev/null || true
      systemctl --user disable galworld-pulse.service 2>/dev/null || true
    fi
    if [[ -f "$unit_dir/galworld-game@.service" ]]; then
      systemctl --user stop 'galworld-game@*.service' 2>/dev/null || true
    fi
  fi

  if [[ -d "$HOME/.config/galworld" && ! -e "$HOME/.config/moeshelf" ]]; then
    mv "$HOME/.config/galworld" "$HOME/.config/moeshelf"
    echo "已迁移配置目录: ~/.config/galworld → ~/.config/moeshelf"
  fi
  local f
  for f in artifacts.env creds.env; do
    if [[ -f "$HOME/.config/moeshelf/$f" ]]; then
      sed -i 's/^GALWORLD_/MOESHELF_/' "$HOME/.config/moeshelf/$f"
    fi
  done
  if [[ -f "$HOME/.config/galworld-update.env" && ! -e "$HOME/.config/moeshelf-update.env" ]]; then
    mv "$HOME/.config/galworld-update.env" "$HOME/.config/moeshelf-update.env"
    echo "已迁移更新配置: ~/.config/galworld-update.env → ~/.config/moeshelf-update.env"
  fi
  if [[ -f "$HOME/.config/moeshelf-update.env" ]]; then
    sed -i 's/^GALWORLD_/MOESHELF_/' "$HOME/.config/moeshelf-update.env"
  fi

  if [[ "$ROOT" == "$HOME/moeshelf" && ! -e "$ROOT" && -d "$HOME/galworld" ]]; then
    mv "$HOME/galworld" "$ROOT"
    ROOT_MIGRATED=1
    echo "已迁移根目录: ~/galworld → ~/moeshelf"
    # 旧 game.env 存的是绝对路径；根目录改名后逐条重写，否则启动/存档路径失效。
    local gf
    while IFS= read -r -d '' gf; do
      sed -i \
        -e "s|\${GALWORLD_ROOT:-\$HOME/galworld}|$ROOT|g" \
        -e "s|\$HOME/galworld|$ROOT|g" \
        -e "s|$HOME/galworld|$ROOT|g" "$gf"
    done < <(find "$ROOT/games" -type f -name game.env -print0 2>/dev/null || true)
  fi

  # 旧 pulse/game 单元模板仍指向 %h/galworld 与 GALWORLD_*；重写成新名并让后续 daemon-reload 生效。
  if [[ -f "$unit_dir/galworld-pulse.service" && ! -f "$unit_dir/moeshelf-pulse.service" ]]; then
    sed -e 's|%h/galworld|%h/moeshelf|g' -e 's/GALWORLD_/MOESHELF_/g' \
        -e 's/galworld/moeshelf/g' -e 's/Gal World/MoeShelf/g' \
        "$unit_dir/galworld-pulse.service" > "$unit_dir/moeshelf-pulse.service"
  fi
  if [[ -f "$unit_dir/galworld-game@.service" && ! -f "$unit_dir/moeshelf-game@.service" ]]; then
    sed -e 's|%h/galworld|%h/moeshelf|g' -e 's/GALWORLD_/MOESHELF_/g' \
        -e 's/galworld/moeshelf/g' -e 's/Gal World/MoeShelf/g' \
        "$unit_dir/galworld-game@.service" > "$unit_dir/moeshelf-game@.service"
  fi
  local old_root_abs="${GALWORLD_ROOT:-$HOME/galworld}"
  local old_root_esc; old_root_esc="$(printf '%s' "$old_root_abs" | sed 's/[.[\*^$/&|]/\\&/g')"
  if [[ -f "$unit_dir/moeshelf-pulse.service" && "$old_root_abs" != "$HOME/galworld" ]]; then
    sed -i "s|$old_root_esc|$ROOT|g" "$unit_dir/moeshelf-pulse.service"
  fi
  if [[ -f "$unit_dir/moeshelf-game@.service" && "$old_root_abs" != "$HOME/galworld" ]]; then
    sed -i "s|$old_root_esc|$ROOT|g" "$unit_dir/moeshelf-game@.service"
  fi
  if [[ -f "$unit_dir/moeshelf-pulse.service" ]]; then
    LEGACY_PULSE_UNIT=1
  fi

  if [[ -f "$ROOT/lib/gal-world-portal.jar" && ! -e "$ROOT/lib/moeshelf-portal.jar" ]]; then
    mv "$ROOT/lib/gal-world-portal.jar" "$ROOT/lib/moeshelf-portal.jar"
    echo "已迁移旧 jar: lib/gal-world-portal.jar → lib/moeshelf-portal.jar"
  fi
  local suffix
  for suffix in .mv.db .trace.db .lock.db; do
    if [[ -f "$ROOT/data/portal/gal-world$suffix" && ! -e "$ROOT/data/portal/moeshelf$suffix" ]]; then
      mv "$ROOT/data/portal/gal-world$suffix" "$ROOT/data/portal/moeshelf$suffix"
      echo "已迁移数据库: gal-world$suffix → moeshelf$suffix"
    fi
  done
  if [[ -f "$ROOT/data/certs/galworld.p12" && ! -e "$ROOT/data/certs/moeshelf.p12" ]]; then
    mv "$ROOT/data/certs/galworld.p12" "$ROOT/data/certs/moeshelf.p12"
    echo "已迁移证书: galworld.p12 → moeshelf.p12"
  fi
  rm -f "$ROOT/bin/galworld" "$ROOT/bin/galworld-sudo" \
        "$unit_dir/galworld-portal.service" "$unit_dir/galworld-pulse.service" \
        "$unit_dir/galworld-game@.service"
}

ROOT_MIGRATED=0
LEGACY_PULSE_UNIT=0
migrate_legacy_install
if [[ "$CERT_PASS_SPECIFIED" -eq 0 && -f "$HOME/.config/moeshelf/creds.env" ]]; then
  saved_pass="$(sed -n 's/^MOESHELF_KEYSTORE_PASSWORD=//p' "$HOME/.config/moeshelf/creds.env" | head -1)"
  if [[ -n "$saved_pass" ]]; then CERT_PASS="$saved_pass"; fi
fi

# ---------- 0. 提权入口脚本与系统依赖 ----------
# 提权入口 moeshelf-sudo 同时承担两件事：
#   1) 后台「一键部署」的固定提权动作（sudoers 只放行这几个子命令）；
#   2) 下面的系统依赖安装——包清单只维护这一份，避免 deploy.sh 与门户命令表各写一套。
# 旧版本脚本自带的包数组已删除：两份清单漂移的表现是「全新机器装完仍缺包」。
say "生成提权入口脚本"
mkdir -p "$ROOT/bin"
write_sudo_wrapper() {
  cat > "$ROOT/bin/moeshelf-sudo" <<'WRAPPER'
#!/usr/bin/env bash
# moeshelf-sudo-version: 4
# MoeShelf 固定提权入口 —— 由 deploy.sh 生成，只实现后台部署需要的几个动作。
# 必须经 sudo 调用（sudoers 放行的也是这里的子命令），参数只接受下表里的值。
set -euo pipefail

target_user() {
  local u="${SUDO_USER:-}"
  if [[ -z "$u" || "$u" = "root" ]]; then
    echo "moeshelf-sudo: 需要通过 sudo 调用（SUDO_USER 为空）" >&2
    exit 2
  fi
  printf '%s' "$u"
}

# 禁止 unattended-upgrades 自动升级 JDK 运行时。
#
# 门户是长期运行的 Java 进程。openjdk-21-jre-headless 在它运行中被替换后，
# 内存里的 JDK 与磁盘上的 lib/jspawnhelper 版本不再匹配，此后每一次
# fork() 子进程都会失败：
#   Incorrect Java version: 21.0.13.0.3+1-1~24.04.1
#   jspawnhelper version 21.0.13.1+2-1~24.04.1-24.04.1
# 所有 ProcessBuilder / Runtime.exec 调用静默失效 —— 最典型的表现是
# SystemdSessionManager 调不到 systemctl，会话状态永远是 UNKNOWN，
# 页面启动进度条卡在 55%（2026-11-20 实测，潜伏 4 小时才被发现）。
#
# 用 Unattended-Upgrade::Package-Blacklist 而不是 apt preferences pin：
# 前者只影响自动升级，手工 `apt-get install --only-upgrade` 不受限制，
# 运维要打安全补丁时不会被挡住。包名带 `$` 锚定结尾，避免误伤
# openjdk-21-jre-headless-dbgsym 之类的兄弟包。
#
# 独立文件（51moeshelf-*）不覆盖发行版的 50/52 配置：本机可能还承载
# 其它服务，改全局 unattended 策略风险太大。
jdk_autoupgrade_off() {
  local conf=/etc/apt/apt.conf.d/51moeshelf-jdk-autoupgrade
  cat > "$conf" <<'PIN'
// MoeShelf：禁止 unattended-upgrades 自动升级 JDK 运行时。
// 门户是长期运行的 Java 进程，运行中被替换 JDK 会让内存镜像与磁盘上的
// jspawnhelper 版本不匹配，此后所有 fork() 子进程失败（systemctl 调不到、
// 会话状态永远 UNKNOWN、页面启动进度条卡 55%）。详见 docs/JDK-DRIFT.md。
// 手工升级不受影响：apt-get install --only-upgrade openjdk-21-jre-headless 仍可用。
Unattended-Upgrade::Package-Blacklist {
    "openjdk-21-jre-headless$";
    "openjdk-21-jre$";
};
PIN
  chmod 644 "$conf"
  # apt-config 能解析到这两条才算生效；解析不到说明文件写坏了或 apt 版本不认。
  if apt-config dump 2>/dev/null | grep -q 'openjdk-21-jre-headless\$'; then
    echo "已禁止 unattended-upgrades 自动升级 JDK（$conf）"
  else
    echo "警告：$conf 已写入但 apt-config 未识别，请手工检查" >&2
  fi
}

case "${1:-}" in
  packages)
    # wine 是 32 位二进制，缺 i386 架构则所有 :i386 包都装不上
    if ! dpkg --print-foreign-architectures | grep -qx i386; then
      dpkg --add-architecture i386
    fi
    apt-get update -q || echo "警告：apt-get update 失败，继续尝试安装"
    DEBIAN_FRONTEND=noninteractive apt-get install -y -q \
      openjdk-21-jre-headless curl openssl \
      x11-utils xvfb xdotool pulseaudio pulseaudio-utils python3-venv fonts-wqy-microhei
    DEBIAN_FRONTEND=noninteractive apt-get install -y -q \
      libc6:i386 libstdc++6:i386 libfreetype6:i386 libfontconfig1:i386 \
      libx11-6:i386 libxext6:i386 libxrender1:i386 libxi6:i386 \
      libxcursor1:i386 libxrandr2:i386 libxinerama1:i386 libxfixes3:i386 \
      libxcomposite1:i386 libgl1:i386 libasound2t64:i386 \
      libgnutls30t64:i386 libpulse0:i386
    jdk_autoupgrade_off
    ;;
  jdk-autoupgrade-off)
    jdk_autoupgrade_off
    ;;
  wine-deps)
    # wow64 Wine 的编译依赖（源码 --enable-archs=i386,x86_64）。只加构建期包，
    # 运行期仍是 packages 分支那套 i386 运行库，二者不冲突。
    DEBIAN_FRONTEND=noninteractive apt-get install -y -q \
      build-essential bison flex gcc-multilib gcc-mingw-w64-x86-64 gcc-mingw-w64-i686 \
      libx11-dev libxext-dev libxrender-dev libxfixes-dev libxi-dev libxcursor-dev \
      libxrandr-dev libxinerama-dev libxcomposite-dev libfreetype-dev libfontconfig-dev \
      libgnutls28-dev libasound2-dev libpulse-dev libgl1-mesa-dev libvulkan-dev \
      libudev-dev libxml2-dev libxslt1-dev libpng-dev libjpeg-dev libkrb5-dev \
      libcups2-dev libdbus-1-dev libsane-dev libgphoto2-dev libpcap-dev libpcsclite-dev \
      libsdl2-dev libwayland-dev libxkbcommon-dev libxkbregistry-dev libosmesa6-dev \
      ocl-icd-opencl-dev libncurses-dev libavcodec-dev libavformat-dev libavutil-dev \
      libgstreamer1.0-dev libgstreamer-plugins-base1.0-dev gettext autoconf
    ;;
  snd-aloop)
    # 每张 snd-aloop 卡只有 8 个 subdevice（pcm_substreams 上限 1-8），
    # 单卡最多服务 8 个游戏。装两张卡把容量提到 16。
    #
    # 必须写 enable=1,1：只写 index=0,1 不会让模块多建卡（实测两张都配了
    # 也只有一个 /proc/asound/cards 条目），enable 才是"这张卡要不要启用"。
    # 要更多容量就加长这两个列表，并同步 GameSlotAllocator.LOOPBACK_CARDS。
    echo "options snd-aloop enable=1,1 index=0,1" > /etc/modprobe.d/snd-aloop.conf
    echo snd-aloop > /etc/modules-load.d/snd-aloop.conf
    modprobe -r snd-aloop 2>/dev/null || true
    modprobe snd-aloop
    ;;
  audio-group)
    usermod -aG audio "$(target_user)"
    ;;
  linger)
    loginctl enable-linger "$(target_user)"
    ;;
  uninstall-sys)
    rm -f /etc/modules-load.d/snd-aloop.conf /etc/modprobe.d/snd-aloop.conf
    modprobe -r snd-aloop 2>/dev/null || true
    gpasswd -d "$(target_user)" audio 2>/dev/null || true
    # JDK 自动升级的豁免只服务于门户，卸载时一并撤掉，恢复发行版默认行为。
    rm -f /etc/apt/apt.conf.d/51moeshelf-jdk-autoupgrade
    ;;
  uninstall-packages)
    # 彻底卸载：切环境前要把运行时依赖清干净，否则残留的旧包会影响下一套方案。
    # JDK 是门户自己的运行前提，必须留着；curl/openssl 也是基础工具，不动。
    DEBIAN_FRONTEND=noninteractive apt-get purge -y -q \
      x11-utils xvfb xdotool pulseaudio pulseaudio-utils python3-venv fonts-wqy-microhei \
      || echo "警告：部分基础包卸载失败"
    i386_pkgs="$(dpkg -l | awk '/^ii .*:i386/ {print $2}')"
    if [[ -n "$i386_pkgs" ]]; then
      # i386 里有 essential 包（libc6:i386），apt 默认拒绝，需要显式放行
      # shellcheck disable=SC2086
      DEBIAN_FRONTEND=noninteractive apt-get purge -y -q --allow-remove-essential $i386_pkgs \
        || echo "警告：部分 i386 包卸载失败"
    fi
    dpkg --remove-architecture i386 2>/dev/null || true
    apt-get autoremove -y -q || true
    ;;
  *)
    echo "用法: moeshelf-sudo {packages|jdk-autoupgrade-off|wine-deps|snd-aloop|audio-group|linger|uninstall-sys|uninstall-packages}" >&2
    exit 64
    ;;
esac
echo "moeshelf-sudo: $1 完成"
WRAPPER
  chmod 755 "$ROOT/bin/moeshelf-sudo"
}
write_sudo_wrapper
echo "已生成: $ROOT/bin/moeshelf-sudo"

install_system_deps() {
  # 代表性检查：全部到位就跳过，避免每次部署都跑一遍 apt update
  local -a probes=(openjdk-21-jre-headless xvfb pulseaudio python3-venv fonts-wqy-microhei libc6:i386)
  local pkg
  local missing=0

  if ! command -v apt-get >/dev/null 2>&1 || ! command -v dpkg-query >/dev/null 2>&1; then
    echo "未找到 apt-get/dpkg-query：非 Debian/Ubuntu 系，跳过自动安装"
    echo "请自行确认已装好 xvfb / pulseaudio / python3-venv / 文泉驿字体 / i386 运行库 / JDK 21"
    return 0
  fi

  for pkg in "${probes[@]}"; do
    if ! dpkg-query -W -f='${Status}' "$pkg" 2>/dev/null | grep -q 'install ok installed'; then
      missing=1
    fi
  done
  if [[ "$missing" -eq 0 ]]; then
    echo "已就绪"
    return 0
  fi

  echo "缺少基础包，通过提权入口安装…"
  # 首次运行没有缓存凭据时这一步会失败，与旧版要求一致：先 sudo -v 再跑
  if sudo -n "$ROOT/bin/moeshelf-sudo" packages; then
    echo "已安装"
    return 0
  fi
  echo "!! 安装失败：先执行 sudo -v 解锁凭据后重跑，或手工执行:"
  echo "!!   sudo $ROOT/bin/moeshelf-sudo packages"
  fail "系统依赖安装失败"
}

say "安装系统依赖"
if [[ "$SKIP_DEPS" -eq 1 ]]; then
  echo "已指定 --skip-deps，跳过"
else
  install_system_deps
fi

# ---------- 1. 运行环境 ----------
say "检查运行环境"
command -v systemctl >/dev/null || fail "缺少 systemctl：本脚本依赖 systemd user 单元"
command -v curl >/dev/null || fail "缺少 curl：健康检查需要"
if ! systemctl --user is-system-running >/dev/null 2>&1; then
  echo "警告：systemd --user 未就绪，单元注册可能失败（非 systemd 环境不支持本方式）"
fi

# ---------- 2. JDK 17+ ----------
say "检查 JDK"
JAVA_BIN="${JAVA_BIN:-}"
if [[ -z "$JAVA_BIN" ]]; then
  if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then
    JAVA_BIN="$JAVA_HOME/bin/java"
  else
    JAVA_BIN="$(command -v java || true)"
  fi
fi
[[ -n "$JAVA_BIN" && -x "$JAVA_BIN" ]] || fail "找不到 java；请安装 JDK 17+ 或设置 JAVA_HOME"
JAVA_VER="$("$JAVA_BIN" -version 2>&1 | awk -F'"' '/version/ {print $2; exit}')"
JAVA_MAJOR="${JAVA_VER%%.*}"
# PATH 里的 java 可能是 JDK 8（例如 Nexus 自带的），自动找机器上可用的 17+
if ! [[ "$JAVA_MAJOR" =~ ^[0-9]+$ ]] || [[ "$JAVA_MAJOR" -lt 17 ]]; then
  for cand in /usr/lib/jvm/*/bin/java /opt/*/bin/java "$HOME"/.jdks/*/bin/java; do
    [[ -x "$cand" ]] || continue
    v="$("$cand" -version 2>&1 | awk -F'"' '/version/ {print $2; exit}')"
    maj="${v%%.*}"
    if [[ "$maj" =~ ^[0-9]+$ ]] && [[ "$maj" -ge 17 ]]; then
      JAVA_BIN="$cand"; JAVA_VER="$v"; JAVA_MAJOR="$maj"
      break
    fi
  done
fi
[[ "$JAVA_MAJOR" =~ ^[0-9]+$ ]] || fail "无法识别 JDK 版本: $JAVA_VER"
[[ "$JAVA_MAJOR" -ge 17 ]] || fail "需要 JDK 17+，当前: $JAVA_VER（$JAVA_BIN）"
echo "使用: $JAVA_BIN ($JAVA_VER)"

# 旧证书别名是 galworld；直接改名文件而不改别名，新 unit 的 MOESHELF_KEY_ALIAS=moeshelf 会起不来。
if [[ -f "$ROOT/data/certs/moeshelf.p12" ]]; then
  KEYTOOL="$(dirname "$JAVA_BIN")/keytool"
  [[ -x "$KEYTOOL" ]] || KEYTOOL="$(command -v keytool || true)"
  if [[ -n "$KEYTOOL" && -x "$KEYTOOL" ]] \
      && "$KEYTOOL" -list -alias galworld -keystore "$ROOT/data/certs/moeshelf.p12" -storepass "$CERT_PASS" >/dev/null 2>&1; then
    if "$KEYTOOL" -changealias -alias galworld -destalias moeshelf \
        -keystore "$ROOT/data/certs/moeshelf.p12" -storepass "$CERT_PASS" >/dev/null 2>&1; then
      echo "已迁移证书别名: galworld → moeshelf"
    else
      echo "!! 证书别名迁移失败；请加 --force-cert 重新生成证书"
    fi
  fi
fi

# ---------- 3. 找 jar ----------
say "定位 jar"
if [[ -n "$JAR_ARG" ]]; then
  JAR="$JAR_ARG"
elif compgen -G "$REPO_ROOT/portal/target/moeshelf-portal-*.jar" >/dev/null; then
  JAR="$(ls -1 "$REPO_ROOT"/portal/target/moeshelf-portal-*.jar | head -1)"
elif [[ -f "$ROOT/lib/moeshelf-portal.jar" ]]; then
  JAR=""
  echo "沿用已安装的 $ROOT/lib/moeshelf-portal.jar"
elif [[ -f "$ROOT/lib/gal-world-portal.jar" ]]; then
  JAR=""
  echo "沿用已安装的 $ROOT/lib/gal-world-portal.jar（旧文件名）"
else
  fail "找不到 jar：用 --jar 指定，或在 portal/target 下先 mvn package"
fi
[[ -z "$JAR" || -f "$JAR" ]] || fail "jar 不存在: $JAR"

# ---------- 4. 目录与 jar ----------
say "创建目录"
mkdir -p "$ROOT"/{lib,data,data/certs,data/logs,games,logs,bin}
if [[ -n "$JAR" ]]; then
  cp -f "$JAR" "$ROOT/lib/moeshelf-portal.jar"
  echo "已安装: $ROOT/lib/moeshelf-portal.jar ($(du -h "$JAR" | cut -f1))"
fi

# ---------- 5. 证书 ----------
KEYSTORE="$ROOT/data/certs/moeshelf.p12"
if [[ "$TLS" -eq 1 && "$SKIP_CERT" -eq 0 ]]; then
  if [[ -f "$KEYSTORE" && "$FORCE_CERT" -eq 0 ]]; then
    echo "证书已存在，跳过（--force-cert 可重建）: $KEYSTORE"
  else
    say "生成自签证书"
    command -v openssl >/dev/null || fail "需要 openssl 生成证书；可加 --no-tls 跳过"
    TMP_DIR="$(mktemp -d)"
    trap 'rm -rf "$TMP_DIR"' EXIT
    openssl req -x509 -newkey rsa:2048 -sha256 -days 3650 -nodes \
      -keyout "$TMP_DIR/key.pem" -out "$TMP_DIR/cert.pem" \
      -subj "/CN=moeshelf" -addext "subjectAltName=DNS:localhost,IP:127.0.0.1" >/dev/null 2>&1
    openssl pkcs12 -export -inkey "$TMP_DIR/key.pem" -in "$TMP_DIR/cert.pem" \
      -name moeshelf -passout "pass:$CERT_PASS" -out "$KEYSTORE"
    chmod 600 "$KEYSTORE"
    echo "已写入: $KEYSTORE"
  fi
elif [[ "$TLS" -eq 1 ]]; then
  echo "已指定 --skip-cert：沿用现有 $KEYSTORE（不存在时服务会启动失败）"
fi

# ---------- 5.5 部署令牌与元件仓库 ----------
# 页面「一键部署」要用令牌；未配置固定令牌时后端每次启动随机生成，只能翻 journal 抄，
# 无法做到无人值守。这里一律写一个固定令牌进单元，重启后不变。
say "准备部署令牌"
UNIT_DIR="$HOME/.config/systemd/user"
mkdir -p "$UNIT_DIR"
UNIT_FILE="$UNIT_DIR/$UNIT.service"
if [[ -n "$DEPLOY_TOKEN" ]]; then
  TOKEN_ORIGIN="指定"
elif [[ -f "$UNIT_FILE" ]] && grep -q '^Environment=MOESHELF_DEPLOY_TOKEN=' "$UNIT_FILE"; then
  DEPLOY_TOKEN="$(sed -n 's/^Environment=MOESHELF_DEPLOY_TOKEN=//p' "$UNIT_FILE" | head -1)"
  TOKEN_ORIGIN="沿用"
fi
if [[ -z "$DEPLOY_TOKEN" ]]; then
  if command -v openssl >/dev/null 2>&1; then
    DEPLOY_TOKEN="$(openssl rand -hex 16)"
  else
    DEPLOY_TOKEN="$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')"
  fi
  TOKEN_ORIGIN="生成"
fi
echo "部署令牌（$TOKEN_ORIGIN）：$DEPLOY_TOKEN"

# 元件仓库账号：密码更适合放文件（命令行与 ps 都看得见）。账号密码统一落
# ~/.config/moeshelf/artifacts.env（0600），由 systemd 以 EnvironmentFile 读取；
# 之后重跑 deploy.sh 不传也能沿用。
CREDS_DIR="$HOME/.config/moeshelf"
CREDS_FILE="$CREDS_DIR/artifacts.env"
if [[ -z "$ARTIFACT_PASS" && -n "$ARTIFACT_PASS_FILE" ]]; then
  [[ -r "$ARTIFACT_PASS_FILE" ]] || fail "读不到元件密码文件: $ARTIFACT_PASS_FILE"
  ARTIFACT_PASS="$(tr -d '\r\n' < "$ARTIFACT_PASS_FILE")"
fi
if [[ -z "$ARTIFACT_USER" && -z "$ARTIFACT_PASS" && -f "$CREDS_FILE" ]]; then
  ARTIFACT_USER="$(sed -n 's/^MOESHELF_ARTIFACT_USER=//p' "$CREDS_FILE" | head -1)"
  ARTIFACT_PASS="$(sed -n 's/^MOESHELF_ARTIFACT_PASS=//p' "$CREDS_FILE" | head -1)"
  [[ -n "$ARTIFACT_USER" ]] && echo "沿用已保存的元件账号: $CREDS_FILE"
fi
if [[ -n "$ARTIFACT_USER" || -n "$ARTIFACT_PASS" ]]; then
  mkdir -p "$CREDS_DIR"
  chmod 700 "$CREDS_DIR"
  (umask 077
   printf 'MOESHELF_ARTIFACT_USER=%s\nMOESHELF_ARTIFACT_PASS=%s\n' \
     "$ARTIFACT_USER" "$ARTIFACT_PASS" > "$CREDS_FILE")
  chmod 600 "$CREDS_FILE"
  echo "元件账号已写入: $CREDS_FILE"
fi

# 元件仓库地址：不显式给就按候选顺序探测，避免新机沿用 application.yml 里的 127.0.0.1。
# 探测只认 manifest.json 可达（200），401 说明需要账号，其它候选继续试。
say "探测元件仓库"
resolve_artifact_nexus() {
  local cand code
  local -a auth=()
  if [[ -n "$ARTIFACT_USER" ]]; then
    auth=(-u "$ARTIFACT_USER:${ARTIFACT_PASS:-}")
  fi
  local IFS=','
  for cand in $ARTIFACT_CANDIDATES; do
    cand="${cand% }"; cand="${cand# }"; cand="${cand%/}"
    [[ -n "$cand" ]] || continue
    code="$(curl -sk -m 5 "${auth[@]}" -o /dev/null -w '%{http_code}' "$cand/manifest.json" || true)"
    code="${code:-000}"
    if [[ "$code" = "200" ]]; then
      ARTIFACT_NEXUS="$cand"
      echo "使用: $cand"
      return 0
    fi
    echo "跳过 $cand（HTTP $code）"
  done
  echo "!! 没有可用的元件仓库：页面「一键安装」的 Wine / Selkies 会下载失败"
  echo "!! 用 --artifact-nexus <url> 或 MOESHELF_ARTIFACT_NEXUS 指定"
  return 0
}
if [[ -n "$ARTIFACT_NEXUS" ]]; then
  echo "使用: $ARTIFACT_NEXUS（已指定）"
else
  resolve_artifact_nexus
fi

# ---------- 5.6 固定提权入口 ----------
# 后台「一键部署」的提权步骤原先走 `sudo -n sh -c "<整行>"`，页面必须输密码，
# 而放行 sh 的 sudoers 等于放行任意 root 命令。这里装一个只实现固定动作的包装脚本，
# sudoers 只放行对应子命令：既不需要密码，权限边界也仍然是「只能做这几件事」。
SUDO_WRAPPER="/usr/local/sbin/moeshelf-sudo"
SUDOERS_FILE="/etc/sudoers.d/moeshelf-deploy"
say "安装提权入口"

install_sudo_entry() {
  local tmp_sudoers sub
  tmp_sudoers="$(mktemp)"
  {
    echo "# 由 moeshelf deploy.sh 生成：只放行固定提权入口，勿手工改"
    for sub in packages jdk-autoupgrade-off wine-deps snd-aloop audio-group linger uninstall-sys uninstall-packages; do
      echo "$(id -un) ALL=(root) NOPASSWD: $SUDO_WRAPPER $sub"
    done
  } > "$tmp_sudoers"
  if sudo -n install -o root -g root -m 0755 "$ROOT/bin/moeshelf-sudo" "$SUDO_WRAPPER" \
      && sudo -n visudo -cf "$tmp_sudoers" >/dev/null \
      && sudo -n install -o root -g root -m 0440 "$tmp_sudoers" "$SUDOERS_FILE"; then
    rm -f "$tmp_sudoers"
    return 0
  fi
  rm -f "$tmp_sudoers"
  return 1
}

if [[ "$NO_SUDOERS" -eq 1 ]]; then
  echo "已指定 --no-sudoers，跳过（页面仍需 sudo 密码）"
elif [[ "$(id -u)" -eq 0 ]]; then
  echo "以 root 运行，跳过 sudoers 安装（门户不要用 root 跑）"
elif install_sudo_entry && sudo -n -l "$SUDO_WRAPPER" audio-group >/dev/null 2>&1; then
  echo "已安装: $SUDO_WRAPPER"
  echo "已写入: $SUDOERS_FILE"
  echo "后台「一键部署」不再需要 sudo 密码"
  # 旧版提权入口与 apt 配置在迁移后不再使用，借已缓存的 sudo 凭据顺手清掉。
  if ! sudo -n rm -f /etc/sudoers.d/galworld-deploy /usr/local/sbin/galworld-sudo \
      /etc/apt/apt.conf.d/51galworld-jdk-autoupgrade 2>/dev/null; then
    echo "!! 未能清理旧版提权入口/apt 配置，请手工检查 /etc/sudoers.d/galworld-deploy"
  fi
else
  echo "!! 自动安装失败（需要一次性 sudo 凭据）"
  echo "!! 手工执行:"
  echo "!!   sudo install -o root -g root -m 0755 $ROOT/bin/moeshelf-sudo $SUDO_WRAPPER"
  echo "!!   sudo sh -c 'for s in packages jdk-autoupgrade-off wine-deps snd-aloop audio-group linger uninstall-sys; do echo \"$(id -un) ALL=(root) NOPASSWD: $SUDO_WRAPPER \$s\"; done > $SUDOERS_FILE && chmod 440 $SUDOERS_FILE'"
  echo "!!   sudo visudo -cf $SUDOERS_FILE"
fi

# ---------- 6. systemd 用户单元 ----------
say "写入 systemd 用户单元"
# 元件源写进单元；账号密码走 EnvironmentFile：单元文件是 0644，密码不能落在里面
EXTRA_ENV=""
if [[ -n "$ARTIFACT_NEXUS" ]]; then
  EXTRA_ENV+="Environment=MOESHELF_ARTIFACT_NEXUS=$ARTIFACT_NEXUS"$'\n'
fi
if [[ -f "$CREDS_FILE" ]]; then
  EXTRA_ENV+="EnvironmentFile=-$CREDS_FILE"$'\n'
fi
# 证书口令同样走 0600 的 EnvironmentFile，避免明文写进 0644 的单元文件
if [[ "$TLS" -eq 1 ]]; then
  CREDS_ENV="$CREDS_DIR/creds.env"
  mkdir -p "$CREDS_DIR"
  chmod 700 "$CREDS_DIR"
  (umask 077
   printf 'MOESHELF_KEYSTORE_PASSWORD=%s\n' "$CERT_PASS" > "$CREDS_ENV")
  chmod 600 "$CREDS_ENV"
  EXTRA_ENV+="EnvironmentFile=-$CREDS_ENV"$'\n'
fi
cat > "$UNIT_DIR/$UNIT.service" <<EOF
[Unit]
Description=MoeShelf Portal (game library + session control)
After=network.target

[Service]
Type=simple
Environment=MOESHELF_ROOT=$ROOT
Environment=XDG_RUNTIME_DIR=/run/user/%U
Environment=MOESHELF_TLS=$([[ "$TLS" -eq 1 ]] && echo true || echo false)
Environment=MOESHELF_KEYSTORE=$KEYSTORE
Environment=MOESHELF_KEY_ALIAS=moeshelf
Environment=MOESHELF_PORTAL_PORT=$PORT
Environment=MOESHELF_DEPLOY_ALLOW_SUDO_PASSWORD=$ALLOW_SUDO_PASSWORD
Environment=MOESHELF_DEPLOY_TOKEN=$DEPLOY_TOKEN
$EXTRA_ENV
ExecStart=$JAVA_BIN -Xms128m -Xmx512m -Dfile.encoding=UTF-8 \\
  -jar $ROOT/lib/moeshelf-portal.jar
# Restart=on-failure 不只是「崩了重拉」：JdkDriftWatchdog 在检测到
# unattended-upgrades 于运行中替换 JDK 时会 System.exit(1)，
# 靠这条让门户用新 JDK 重新起来。删掉它，JDK 在线升级后门户会带着
# 已失效的 fork 能力继续跑（systemctl 调不到、会话状态永远 UNKNOWN）。
Restart=on-failure
RestartSec=5
TimeoutStopSec=20

[Install]
WantedBy=default.target
EOF
echo "已写入: $UNIT_DIR/$UNIT.service"

# ---------- 7. 启动 ----------
say "启动服务"
# 门户是 --user 单元：没开 linger 时，最后一个登录会话结束 systemd 会把用户管理器
# 连同门户一起停掉，表现为「SSH 一断开网站就打不开」。这里必须真的开起来，不能只提示。
if ! loginctl show-user "$(id -un)" -p Linger 2>/dev/null | grep -q 'Linger=yes'; then
  echo "未开启 linger，尝试开启（需要 sudo）…"
  if sudo -n loginctl enable-linger "$(id -un)" 2>/dev/null; then
    echo "已开启 linger: $(id -un)"
  else
    echo "!! 自动开启失败，请手工执行: sudo loginctl enable-linger $(id -un)"
    echo "!! 否则注销 SSH 后门户会随用户管理器一起停止"
  fi
fi
systemctl --user daemon-reload
if [[ -f "$UNIT_DIR/moeshelf-pulse.service" ]]; then
  systemctl --user enable --now moeshelf-pulse.service >/dev/null 2>&1 || true
fi
systemctl --user enable "$UNIT.service" >/dev/null 2>&1 || true
systemctl --user restart "$UNIT.service"
echo "等待服务就绪…"
for _ in $(seq 1 40); do
  if systemctl --user is-active --quiet "$UNIT.service"; then break; fi
  sleep 1
done
systemctl --user is-active "$UNIT.service" || {
  journalctl --user -u "$UNIT.service" -n 40 --no-pager
  fail "服务未启动"
}

# ---------- 8. 放行端口 ----------
# 只在 ufw 已启用时补规则：没有防火墙的机器不需要，也不该在这里装防火墙。
if command -v ufw >/dev/null 2>&1 && sudo -n ufw status 2>/dev/null | head -1 | grep -q 'Status: active'; then
  say "放行防火墙端口 $PORT/tcp"
  if sudo -n ufw allow "$PORT/tcp" >/dev/null 2>&1; then
    echo "已放行 $PORT/tcp"
  else
    echo "!! 放行失败，请手工执行: sudo ufw allow $PORT/tcp"
  fi
fi

# ---------- 9. 健康检查 ----------
say "健康检查"
SCHEME="http"; CURL_TLS=""
if [[ "$TLS" -eq 1 ]]; then SCHEME="https"; CURL_TLS="-k"; fi
for i in $(seq 1 40); do
  CODE="$(curl -s $CURL_TLS -o /dev/null -w '%{http_code}' "$SCHEME://127.0.0.1:$PORT/api/health" || echo 000)"
  if [[ "$CODE" = "200" ]]; then
    echo "health 200（${i}s）"
    echo
    echo "门户: $SCHEME://<server>:$PORT/"
    echo "部署令牌: $DEPLOY_TOKEN"
    echo "（已写入 $UNIT.service，重启后不变；填到后台「管理」页即可）"
    exit 0
  fi
  sleep 1
done
journalctl --user -u "$UNIT" -n 40 --no-pager
fail "健康检查失败（$SCHEME://127.0.0.1:$PORT/api/health 非 200）"
