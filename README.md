# MoeShelf

English | [简体中文](README.zh-CN.md)

A self-hosted cloud gaming platform for Windows visual novels (galgames): deploy games to a Linux or
Windows host and play them in a browser. The portal owns the game library, metadata, sessions, media,
saves and operations; streaming is handled by Selkies (Linux) or Sunshine + Moonlight Web (Windows).

Latest release: see the Releases page. The version number lives only in `portal/pom.xml`; do not
duplicate it in scripts, docs or `package.json`.

Released under the [MIT License](LICENSE). This is a solution built around personal needs, not a
commercial product; self-hosting, issues and PRs are welcome, but no out-of-the-box guarantee.

## Features

- **Optional sign-in on Linux** — administrators create accounts for one shared library.
  Portal verifies signed sessions locally and manages a separate loopback-only auth JVM.
  An uninstalled or disabled module runs no process. Windows support is pending.
- **Browser play** — Selkies on Linux, Sunshine + Moonlight Web on Windows
- **Isolated games** — per-game wine prefix, Xvfb display, ALSA subdevice, audio chain and port
- **Sessions survive disconnects** — closing the browser does not stop the game
- **Library** — hero picks, filters by company / localization group / tag, search, quick start-stop
- **Import wizard** — upload zip / 7z or a folder (chunked, resumable), or use a server directory
- **Metadata and media** — companies / groups / tags, covers, icons, CG rotation, image preloading
- **Saves** — tagged backups, one-click switching, download, five safety guards, automatic original
  snapshot. Save locations are configurable: browse the game directory and pick folders or single
  files, including nested paths (`SteamEmu/Saves`) and per-file saves (`.ksd` / `.sav`)
- **Operations** — one-click deploy / uninstall with live logs, remote update with rollback,
  config snapshots, game package download
- **Playback extras** — heartbeat playtime, idle stop, canvas calibration, latency display, telemetry
- **Smooth streaming** — configurable frame rate (`60,30-60`) and rate control (`crf` / `cbr`) per game;
  a bounded bridge queue drops stale frames instead of letting latency accumulate; windows that open
  smaller than the canvas are enlarged automatically
- **Localization** — English / 简体中文 / 繁體中文 / 日本語 built in; UI and server messages share one
  JSON pack format, so new languages are installed from the admin page or a file drop — no code changes

## Screenshots

![Library: company / tag filters and quick start-stop on cards](docs/images/portal-library.png)

| Game detail | Game edit |
|---|---|
| ![Game detail](docs/images/portal-game.png) | ![Game edit](docs/images/portal-edit.png) |

Sample data only; screenshots contain no game assets.

## Requirements

| Item | Requirement |
|---|---|
| JDK / Node / Maven | 17+ / 20+ / 3.9+ |
| Linux | Ubuntu 22.04+ / 24.04, Wine 9.0, PulseAudio, snd-aloop, Xvfb, Selkies |
| Windows | Windows 10 1903+ / 11 (x64), Sunshine, Moonlight Web, virtual audio cable |

## Build and run

```bash
# Build the frontend and the single jar
cd portal/frontend && npm ci && npm run build
cd .. && mvn -DskipTests package
# Artifact: portal/target/moeshelf-portal-<version>.jar

# Linux: bootstrap base environment, then open https://<host>:8088/
./deploy.sh

# Windows (Administrator PowerShell)
.\deploy\win\install.ps1 -Jar ..\portal\target\moeshelf-portal-<version>.jar
```

HTTPS is required: the play page embeds a WebCodecs-based stream that needs a secure context.

Development: backend `MOESHELF_PORTAL_PORT=8080 mvn spring-boot:run` under `portal/`; frontend
`npm run dev` under `portal/frontend/` on `:5173`. Run `mvn test` in both `portal/` and `auth/`, then
`npm test && npm run check:theme` in `portal/frontend/`. The release script passes the Portal version
to the independent `auth/pom.xml` via `-Drevision` and publishes both jars.

## Usage

1. Open `https://<host>:8088/`; `deploy.sh` prints the deploy token when it finishes.
2. Enter the token under **Admin** to unlock environment info and one-click deploy.
3. Run **Environment info → One-click deploy** to install Wine / Selkies / the audio chain.
4. Import a game under **Games → Import** (upload an archive or folder, or pick a server directory).
5. Start it from the library card and play it on `/play/<id>`.

On Linux, unlock **Admin → Sign-in module** with the deployment token, then install and enable
the module. The first visit opens administrator setup. Once an account exists, the page shows
only the sign-in form. Administrators create other accounts under **Admin → User management**.
The initial administrator cannot be disabled or deleted. Accounts share the library, while
preferences, game progress and save backups are private to each account. The first launch of
each game creates a personal save from its original import snapshot or starts with empty progress.
Only one account can run a given game at a time. Configure nonstandard save paths before play.
Uninstalling keeps accounts and saves by default.

For offline installation, run `bash deploy/release.sh --auth-only`. Place the resulting
`auth/target/moeshelf-auth-<version>.tar.gz` at `$MOESHELF_ROOT/lib/auth/` (or extract it there),
or enter the absolute path of an archive on the server in the panel; the portal verifies it before
moving it into that directory. Installed modules can be replaced with **Overwrite install**, and
**Refresh status** reloads state and probes the running module. See
[configuration](docs/CONFIGURATION.md) for verification and recovery.

Commands: `./deploy.sh --skip-deps` (setup only), `./uninstall.sh --dry-run` (preview removal),
`GITEE_TOKEN=<token> bash deploy/release.sh` (publish a release).

## Documentation

- [`docs/CONFIGURATION.md`](docs/CONFIGURATION.md) — environment variables and credentials files
- [`docs/OPERATIONS.md`](docs/OPERATIONS.md) — deployment details, uninstall, update, recovery, limits
- [`docs/CONTAINER.md`](docs/CONTAINER.md) — container deployment (Dockerfile, compose, container runtime steps)
- [`docs/PORTAL.md`](docs/PORTAL.md) — routes, playtime, canvas calibration, media
- [`docs/ENVIRONMENT.md`](docs/ENVIRONMENT.md) — environment probing, Linux / Windows setup
- [`docs/JDK-DRIFT.md`](docs/JDK-DRIFT.md) — why an online JDK upgrade breaks the portal, and the
  three-layer guard (apt blacklist, drift watchdog, frontend fallback)
- [`docs/WINE-RUNTIME-NOTES.md`](docs/WINE-RUNTIME-NOTES.md) — measured Wine / Selkies findings and
  approaches that were ruled out (wow64, resolution, page cache, input injection under Xvfb)
- [`docs/PLAY-QUALITY-PLAN.md`](docs/PLAY-QUALITY-PLAN.md) — play-quality work (letterbox cropping,
  window resize, 4:4:4, paint-over), with priorities and acceptance checks
- [`docs/GAME-IMPORT-PLAN.md`](docs/GAME-IMPORT-PLAN.md) — import wizard design
- [`CONTRIBUTING.md`](CONTRIBUTING.md) · [`SECURITY.md`](SECURITY.md) ·
  [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md) · [`CHANGELOG.md`](CHANGELOG.md)
- [`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md) — bundled dependencies and licenses

## License

MIT. Game content, localization patches and in-game assets belong to their original authors and are not
included. Third-party components and their license texts are listed in
[`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md) and [`licenses/`](licenses/).

AI coding agents should read [`AGENTS.md`](AGENTS.md) before changing anything.
