<div align="center">

  <img src="app/src/main/res/drawable-nodpi/ic_launcher_logo.png" alt="Antigravity Logo" width="88" height="88" style="border-radius: 18px;" />

  # Antigravity for Android

  <p align="center">
    <a href="README.md"><img src="https://img.shields.io/badge/English-007ACC?style=for-the-badge" alt="English" /></a>
    &nbsp;
    <a href="README.id.md"><img src="https://img.shields.io/badge/Bahasa%20Indonesia-DC3545?style=for-the-badge" alt="Bahasa Indonesia" /></a>
  </p>

  [![Android](https://img.shields.io/badge/Android-11.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://android.com)
  [![Architecture](https://img.shields.io/badge/Architecture-ARM64-blue?style=flat-square)](https://arm.com)
  [![UI](https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white)](https://developer.android.com/jetpack/compose)
  [![Language](https://img.shields.io/badge/Kotlin-2.0.21-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
  [![License](https://img.shields.io/badge/License-AGPL_3.0-blue?style=flat-square)](LICENSE)

  <br /><br />

  <img src="assets/banner.png" alt="Antigravity for Android Showcase" width="100%" />

</div>

Antigravity for Android runs Google Antigravity AI coding agents on Android devices. It provides a standalone ARM64 Linux userspace with a native Jetpack Compose UI, enabling the agent to inspect workspace files, edit code, and run terminal commands (`git`, `bash`, `python`, `pkg`) directly on your phone without a PC.

## Fork Notes (agoy507/Antigravity, v1.0.3-fork)

This fork changes how the app authenticates, to follow the Antigravity Terms of Service updated 1 December 2026 (clause 6): credentials must not be used directly inside third-party software, and the Antigravity runtime must not be modified.

**What changed vs upstream (KuatoDev/Antigravity v1.0.2):**
- **Login is now done by the official Google CLI.** Tapping Sign In runs `agy acp --login`; the CLI prints its own Google login link, the user authorizes in the browser, and pastes the authorization code back — the app only forwards that code to the CLI's stdin. The CLI exchanges the code and writes its own token file.
- **All app-side OAuth was removed:** the hardcoded OAuth `CLIENT_ID`/`CLIENT_SECRET`, the app's own PKCE flow (local listener on :8085), token exchange/refresh, reading token file contents, and pasting raw token JSON. The app only checks whether the CLI's token file *exists* — it never reads its contents.
- **No more binary patching.** The upstream build patched the official `agy` binary at byte level (syscall renames, path rewrites) and patched `libc.so.6` paths. This fork ships the official binary unmodified. The core-update smoke test (`agy --version`) now guards updates: if the pristine binary cannot run on the device, the update fails and the old binary is restored.
- **Quota/tier without the app token.** Direct calls to Google's internal Cloud Code APIs with a Bearer token were removed. Quota now comes only from `agy /usage` and the local Language Server on loopback. The subscription tier is no longer fetched (shown as unknown).
- **Multi-account via per-account CLI data dirs.** Each account keeps its own `antigravity-cli-*` data dir, so switching accounts never rewrites a token file. Account records store metadata only (email/name/picture/tier).
- **The access token is no longer displayed or copyable** anywhere in the UI.

**Known limitations (see ROMBAK.md for the full list):**
- Whether the unmodified official `agy` binary actually runs on Android (no syscall patches) is **unverified** — it must be tested on a real device. If it crashes, full "unmodified harness" compliance is not achievable on Android and only the auth-side fix stands.
- DNS behaviour without the `libc.so.6` resolv.conf path patch is untested on-device.
- The background `agy-daemon` still uses the default account data dir.

Original upstream project: [KuatoDev/Antigravity](https://github.com/KuatoDev/Antigravity) — all credit to Vern (KuatoDev) and contributors (see About in the app). Licensed AGPL-3.0 (see LICENSE).

## Features

- **Jetpack Compose UI**: Lightweight chat interface and code editor built for mobile.
- **Local Linux Userspace**: ARM64 environment with `bash`, `python3`, and CLI tools.
- **Official Agent Core**: Runs the Antigravity `language_server` daemon authenticated via Google OAuth 2.0 PKCE.
- **Package Manager (`pkg`)**: Built-in Bash/AWK package manager for installing CLI tools.
- **Background Daemon (`agy-daemon`)**: Background service handling cron tasks, file watchers, and notifications.
- **Skills & Plugins**: Fetch community skills and plugins directly from the catalogue.

## Related Repositories

- [KuatoDev/antigravity-bootstrap](https://github.com/KuatoDev/antigravity-bootstrap) — Pre-built Linux ARM64 rootfs extracted on first run.
- [KuatoDev/antigravity-catalogue](https://github.com/KuatoDev/antigravity-catalogue) — Skills and plugins catalogue. Submit a pull request here to share custom skills :)

## Requirements

- Android 11+ (`arm64-v8a`)
- Storage & notification permissions

## Community

- **Telegram Channel**: [t.me/vernkuato](https://t.me/vernkuato)
- **Telegram Group**: [t.me/kuatodevprojects](https://t.me/kuatodevprojects)

## Donation

If you find Antigravity for Android useful and want to support its development, you can donate via:

<div align="center">

  <a href="https://saweria.co/kuatodev">
    <img src="assets/saweria-qr.png" alt="Saweria QR Code" width="180" height="180" style="border-radius: 12px; background: white; padding: 8px;" />
  </a>

  <br />

  [![Saweria](https://img.shields.io/badge/Saweria-kuatodev-FAAE2B?style=for-the-badge&logo=coffee&logoColor=black)](https://saweria.co/kuatodev)
  &nbsp;
  [![PayPal](https://img.shields.io/badge/PayPal-vernkuato-00457C?style=for-the-badge&logo=paypal&logoColor=white)](http://paypal.me/vernkuato)

  <p><sub>Scan the QR code above or visit <strong><a href="https://saweria.co/kuatodev">Saweria</a></strong> (QRIS, GoPay, OVO, Dana) or <strong><a href="http://paypal.me/vernkuato">PayPal</a></strong>.</sub></p>

</div>

## Credits

- **[Muhamad Irsyad Al Bana (irsyadbana31)](https://github.com/irsyadbana31)**: ACP live thought streaming, Cloud Code quota sync, native FileProvider opener, and completion notifications.
- **[Douglas (douglasmidiacerta)](https://github.com/douglasmidiacerta)**: Live agent execution status in foreground notifications and Portuguese localization.
- **[Werdik (werdio325-png)](https://github.com/werdio325-png)** — `pkg`, `agy-daemon`, and userspace scripts.
- **[Termux](https://github.com/termux)** — Android ARM64 rootfs base and `libtermux-exec`.
- **[Google DeepMind](https://deepmind.google)** — Antigravity core `language_server`.

---

<div align="center">
  <sub>Licensed under the GNU Affero General Public License v3.0 (AGPL-3.0).</sub>
</div>
