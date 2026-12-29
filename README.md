# MoeShelf

English | [简体中文](README.zh-CN.md)

MoeShelf is a self-hosted cloud gaming platform for anime-style Windows visual novels:
deploy games to a Linux or Windows host and play them in a browser. Linux hosts are recommended —
one-click setup for Wine, Selkies and the audio chain, plus an optional sign-in module. Windows hosts
are supported too, with streaming handled by Sunshine + Moonlight Web. A pre-release build adds
phone-browser play. The portal owns the game library, metadata, sessions, media, saves and
operations.

Latest release: see the Releases page. The version number lives only in `portal/pom.xml`; do not
duplicate it in scripts, docs or `package.json`.

Released under the [MIT License](LICENSE). This is a solution built around personal needs, not a
commercial product; self-hosting, issues and PRs are welcome, but no out-of-the-box guarantee.

## Features

- **Browser play** — Selkies on Linux, Sunshine + Moonlight Web on Windows
- **Phone play (pre-release)** — a responsive mobile layout lets you play from a phone browser,
  with an optional virtual touchpad (off by default), screen wake lock and a single-viewer lease so
  only one device holds a session's stream at a time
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
# Artifact: portal/target/gal-world-portal-<version>.jar

# Linux: bootstrap base environment, then open https://<host>:8088/
./deploy.sh

# Windows (Administrator PowerShell)
.\deploy\win\install.ps1 -Jar ..\portal\target\gal-world-portal-<version>.jar
```

HTTPS is required: the play page embeds a WebCodecs-based stream that needs a secure context.

Development: backend `GALWORLD_PORTAL_PORT=8080 mvn spring-boot:run` under `portal/`; frontend
`npm run dev` under `portal/frontend/` on `:5173`. Tests: `mvn test`, `npm test && npm run check:theme`.

## Usage

1. Open `https://<host>:8088/`; `deploy.sh` prints the deploy token when it finishes.
2. Enter the token under **Admin** to unlock environment info and one-click deploy.
3. Run **Environment info → One-click deploy** to install Wine / Selkies / the audio chain.
4. Import a game under **Games → Import** (upload an archive or folder, or pick a server directory).
5. Start it from the library card and play it on `/play/<id>`.

Commands: `./deploy.sh --skip-deps` (setup only), `./uninstall.sh --dry-run` (preview removal),
`GITEE_TOKEN=<token> bash deploy/release.sh` (publish a release).

## Documentation

- [`docs/CONFIGURATION.md`](docs/CONFIGURATION.md) — environment variables and credentials files
- [`docs/OPERATIONS.md`](docs/OPERATIONS.md) — deployment details, uninstall, update, recovery, limits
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
