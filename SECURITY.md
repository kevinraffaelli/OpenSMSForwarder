# Security policy

SMS Forwarder carries one-time codes and other private messages, so
security reports are welcome and taken seriously.

## Reporting a vulnerability

Please report it **privately**, not in a public issue:

1. Open the repository's
   [private vulnerability report form](https://github.com/kevinraffaelli/OpenSMSForwarder/security/advisories/new)
   (**Security → Report a vulnerability**).
2. Say what is affected (the Android app, the Mini App, or the message
   format), how to reproduce it, and what an attacker gains.

Never include a real bot token, a real key or the text of a real SMS. A
test key and a made-up message are enough.

This is a small project with one maintainer and no fixed response times.
You will get an answer, and credit in the changelog if you want it.

## Supported versions

Only the latest release is maintained. The Mini App can be updated at any
time. The Android app on a phone that has been left alone is updated only
by visiting it, so the encrypted message format (v1) never changes
incompatibly.

## What the design protects, and what it doesn't

[`Specification.md`](Specification.md) §10 has the trust model, §12 the
encryption and §13.5 the Mini App's security rules. In short:

- **Protected:** the sender and the text of every forwarded SMS, against
  Telegram's servers and anyone else who can read the chat. They see only
  ciphertext, the time, the length rounded up to 256 bytes, the number of
  parts and the 8-digit key ID.
- **Not protected, by design:**
  - a compromised phone or Telegram app on the reading side;
  - whoever controls the address the Mini App is served from, or holds
    the bot token: either can show a page that reads the stored key;
  - anyone who can read the SMS on the forwarder phone itself: the app
    protects messages on their way to you, not on that phone.

A report about one of these known limits is still useful if it shows a
cheaper attack, or a way to narrow the limit.

## Things that are in scope

- Any way to make the Android app send SMS content unencrypted, to
  another chat, or to anything but the Telegram Bot API.
- Any way to read the key or the bot token out of either app, its logs,
  its backups or its saved state.
- Weaknesses in the v1 payload format or in either implementation of it
  (`app/src/main/kotlin/dev/smsforwarder/crypto/`, `miniapp/crypto.js`).
- Ways around the Mini App's Content Security Policy, or any network
  request it can be made to send.
- A forged or altered message that the Mini App shows as genuine.

## Known gaps

- Dependencies are pinned by version but not verified by checksum
  ([`README.md`](README.md), "Known limitations").
- `miniapp/vendor/telegram-web-app.js` is Telegram's script. It is pinned
  by SHA-256, and a problem inside it should also go to Telegram.
