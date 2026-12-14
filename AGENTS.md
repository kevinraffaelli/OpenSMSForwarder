# AGENTS.md

## Status

Complete Kotlin/Compose app (`:app`). Delivery moved from WhatsApp
(whatsmeow linked device) to the **Telegram Bot API** because the
forwarder phone must run unattended and WhatsApp linked devices can't be
re-linked without the owner's main phone. `ProjectDescription.md` holds
the architectural intent and `Specification.md` the implementation
contract; this file does not duplicate them.

Every forwarded SMS is sent only as **AES-256-GCM ciphertext** in
`web_app` button URLs (`Specification.md` §3, §12). The Config Activity
has two screens, **Setup** and **Rules** (`Specification.md` §2), and
opens on Rules once setup is complete. Setup covers the whole forwarder
setup, encryption included: the phone holds one key, and **Remove key**
also turns forwarding off, so a new key never restarts it by itself
(`Specification.md` §12.1). The **Telegram
Mini App** (`miniapp/`, `Specification.md` §13) decrypts and displays a
message on the owner's phone and keeps the key in Telegram's
`SecureStorage` (entered once, restored when Telegram can). Keys have
names there, kept in one extra `names` item on that phone, and the Key
screen lists them with Add and Forget: 9 keys at most. Telegram for
Android keeps the place of a forgotten key, so the Key screen also has
**Erase all keys**, the one action that empties the storage
(`Specification.md` §13.3). The Rules screen edits rules fully (all six
predicate types, per-predicate switches, Match all/any). The Mini App
is published as a Cloudflare Worker with static assets (`Specification.md`
§13.6). The checks with a test bot, a real phone and an emulator
passed, and so did the re-check after the two-screen and key-list
changes (`Specification.md` §11). The current version is 1.1.0
(`CHANGELOG.md`). It added an optional second trigger: with
notification access, the app also reads the message notifications of
the phone's default messaging app and of WhatsApp, for messages that
never arrive as SMS (`Specification.md` §14, `docs/DECISIONS.md` D13).
`SETUP.md` is the install runbook: what to prepare, the on-site
install, the acceptance checks, what to do afterwards, and how the
release APK is built and checked. A trial install of 1.0.0 on a real
phone passed on 2026-11-16, and 1.1.0's notification reader was checked
on a real Pixel 8a on 2026-12-14 (`Specification.md` §11). The project
is in maintenance.

The repository is public. `CONTRIBUTING.md` lists the checks every
change must pass, `SECURITY.md` says how to report a vulnerability, and
`.github/workflows/ci.yml` runs the Kotlin tests, Android Lint, the Mini
App tests and the test-vector check on every push and pull request.
Never put personal or deployment details in the repo: no real Mini App
URL, bot name, chat, key, token, home path or APK hash.

## High-signal constraints to honor

- Target: **Google Pixel 8a, Android 12+ (API 31+)**. Do not propose
  solutions that require newer APIs or different device assumptions.
- Lang/UI: **Kotlin + Jetpack Compose**, single Config Activity. The
  Mini App is a static HTML/JS page with no server-side code, no build
  step, no network requests and no third-party code except a pinned
  copy of Telegram's `telegram-web-app.js`. It keeps keys, and the
  names the owner gives them, only in Telegram's `SecureStorage`
  (`Specification.md` §13).
- The forwarder phone runs **unattended** after a one-time on-site setup
  (`Specification.md` §9): nobody operates or maintains the app. The
  phone itself may be in someone's everyday use and keeps its screen
  lock, so after a reboot nothing is forwarded until it is unlocked
  once (`docs/DECISIONS.md` D12). Don't add anything that needs
  periodic human action on that phone.
- Delivery: **official Telegram Bot API over HTTPS**, called in-process
  from Kotlin (`telegram/`). One bot token + one private chat id, both in
  DataStore. No native libraries, no embedded runtimes, no external
  process, no terminal. See `Specification.md` §3–§4.
- Forwarded SMSs go **only** to the owner's private chat with the bot —
  no other destination or channel ever carries SMS content.
- Trigger: **event-driven, manifest-declared `SMS_RECEIVED` receiver** —
  no polling and no long-running service. `SMS_DELIVER` only reaches the
  default SMS app, so don't use it.
- The one exception is the optional notification listener
  (`Specification.md` §14, `docs/DECISIONS.md` D13): Android binds it
  while the owner has granted notification access, and it only answers
  Android's callbacks. It reads **two apps and nothing else**: the
  default messaging app and WhatsApp. Don't add other apps, don't read a
  notification before its package is checked, and keep it free of
  polling and of work between messages.
- **`targetSdk` stays below 37** (`docs/DECISIONS.md` D14): built for
  Android 17, the app would get every code SMS three hours late.
- **No persistence of message/logs/history.** Only rules + configuration
  (DataStore). What the notification reader remembers (message times,
  SHA-256 marks of recent texts) stays in memory and holds no text.
  Don't use WorkManager or any queue for SMS (it writes to disk). See
  `Specification.md` §8.
- Rule engine semantics: **each rule is `match: all` (default) or
  `any` over its enabled predicates; rules are OR'd together.** A rule
  with no enabled predicates never matches. Any enabled rule matching →
  forward; no precedence between rules.
  Six predicate types (`containsKeyword`, `fromNumber`, `regex`,
  `senderName`, `timeWindow`, `forwardAll`) match per `Specification.md` §5.
  **`senderName` requires READ_CONTACTS** and evaluates false when
  contacts are unavailable — do not treat missing contacts as an error.
- Send failure: **at most one quick in-memory retry, then drop** — no
  buffering of SMS content. See `Specification.md` §7.
- SMS content must be **end-to-end encrypted** (AES-256-GCM) before it
  leaves the forwarder phone, and decrypted only in the Mini App. The
  forwarder has no plain-text path: `TelegramClient` sends only the
  encrypted message and the fixed failure notice. Don't add a free-text
  send or any other plain-text path, never send the key through
  Telegram, keep link previews disabled, and never log SMS content, the
  key or the bot token (the receiver logs nothing per SMS).

## Where to look / where to write

- `ProjectDescription.md` — authoritative design intent (architecture,
  stack, non-goals).
- `Specification.md` — delivery mechanism, setup flow, rule semantics,
  failure behavior, persistence, permissions, the unattended-operation
  checklist, end-to-end encryption (§12), the Mini App (§13) and
  messages read from notifications (§14).
- `docs/DECISIONS.md` — the numbered design decisions (D1–D14) and the
  defaults that the specification and code comments cite. Add a new
  decision there, with a new number, rather than changing an old one.
- `CHANGELOG.md` — one entry per released version.

## When implementing

Toolchain versions are recorded in `Specification.md` §1; confirm with
the user before changing them. `telegram/` and `crypto/` are pure JVM —
keep them free of `android.*` imports so their unit tests run on the host.
In `notify/`, only `MessageNotificationListener` may touch Android.
The v1 payload format (`Specification.md` §12.2) is permanent: the
unattended phone can't be updated, so the Mini App must keep decoding
it. The vectors in `testvectors/crypto-v1.json` are part of that
contract: add new vectors (in `generate-crypto-v1.mjs`, then
regenerate), but never change or remove existing ones, and never
generate them from either app's code.
