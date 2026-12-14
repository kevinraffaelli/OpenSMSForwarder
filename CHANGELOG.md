# Changelog

Notable changes to SMS Forwarder. Versions are the Android app's
`versionName`. The Mini App has no version of its own: every change to its
deployed files is listed here, because published copies then need a
redeploy.

## 1.1.0 — 2026-12-14

### Added

- **Messages that don't arrive as SMS.** With notification access, the
  app also reads the message notifications of the phone's default
  messaging app and of WhatsApp, and forwards what matches a rule, the
  same way as an SMS (Specification §14, `docs/DECISIONS.md` D13). This
  covers RCS chats and the code SMS that Android 17 withholds from apps
  for three hours. It is optional: without notification access the app
  works as before.
- The Setup screen has a card "Messages that aren't SMS", with the state
  of notification access and, on Android 15 and later, whether one-time
  codes are readable. That needs an Android setting only adb can make
  (`SETUP.md`).
- The first line of a forwarded message names its source: "SMS from",
  "Message from" or "WhatsApp from".

### Changed

- A sender-name rule compares the name a notification shows, for a
  message read from one. For an SMS nothing changed.
- `docs/DECISIONS.md` D14: the app keeps targeting API 34. Built for
  Android 17, it would get every code SMS three hours late.

The Mini App's files didn't change, so a published copy needs no
redeploy. An update from 1.0.x keeps the token, key and rules.

## 1.0.1 — 2026-11-17

First public release.

### Fixed

- The Setup screen's reminder said "no secure screen lock". The screen
  lock can stay on: after a restart, SMS arrive once the phone has been
  unlocked (Specification §9 item 4).
- The reminder about the Mini App's address no longer assumes a domain
  with auto-renew.
- An unexpected error from the network stack during **Save & check
  token**, **Detect chat** or **Send test message** could close the app.
  It now shows as "Can't reach Telegram", and a forwarded SMS gets its
  one retry (Specification §7).

### Changed

- The app ships only the core Material icon set, not the extended one.
  The release APK went from 48 MB to 26 MB.
- `miniapp/host/stage.sh` and `verify.sh` also run on macOS.
- Comments in `miniapp/app.js` now cite `docs/DECISIONS.md`. The page
  behaves the same, but a published copy must be redeployed for
  `verify.sh` to pass.
- Build cleanup: unused dependencies and options removed. No toolchain
  or library version changed.

### Added

- `docs/DECISIONS.md`, `CONTRIBUTING.md`, `SECURITY.md`,
  `CODE_OF_CONDUCT.md`, this changelog, issue and pull request templates,
  and a CI workflow.

## 1.0.0 — 2026-11-16

Built and tested, never published.

- Android app: rules with six condition types and Match all/any, the
  Setup and Rules screens, AES-256-GCM encryption of every forwarded SMS,
  delivery through the Telegram Bot API as `web_app` buttons.
- Mini App: decrypts and shows a message, keeps up to 9 named keys in
  Telegram's `SecureStorage`, with Add, Forget and Erase all keys.
- The v1 message format and its shared test vectors.
