# SMS Forwarder — Project Specification

This is the implementation contract for SMS Forwarder. It defines the
*mechanism* and *semantics* that `ProjectDescription.md` (the design
intent) deliberately left open. Where the two disagree, this file
governs implementation.

Authoritative design intent (architecture, stack, non-goals) lives in
`ProjectDescription.md` and is not duplicated here. This document
specifies:

1. The **Telegram delivery mechanism** (how forwarded SMSs reach the
   owner through the official Telegram Bot API).
2. The **rule engine semantics** (how multiple rules / predicates
   combine when an SMS arrives).
3. Supporting contracts: setup, routing, persistence, send-failure
   behavior, permissions, unattended operation, and module boundaries.
4. The **end-to-end encryption** of forwarded SMSs (§12) and the
   **Telegram Mini App** that decrypts them on the owner's phone (§13).
5. The optional **notification reader** for messages that don't arrive
   as SMS: RCS chats, code SMS that Android withholds, and WhatsApp
   (§14).

Target device assumptions (Google Pixel 8a, Android 12+ / API 31+) and
the outer architecture (single APK = Config Activity + SMS receiver,
plus the Mini App on the owner's phone) come from
`ProjectDescription.md` and are binding.

## Contents

- [Why Telegram and not WhatsApp](#why-telegram-and-not-whatsapp)
- [1. Toolchain](#1-toolchain)
- [2. Module Layout](#2-module-layout)
- [3. Telegram Delivery Mechanism](#3-telegram-delivery-mechanism)
- [4. Setup Flow](#4-setup-flow)
- [5. Rule Engine Semantics](#5-rule-engine-semantics)
- [6. Forwarding Flow](#6-forwarding-flow)
- [7. Send-Failure Behavior](#7-send-failure-behavior)
- [8. Persistence Model](#8-persistence-model)
- [9. Permissions, Lifecycle & Unattended Operation](#9-permissions-lifecycle--unattended-operation)
- [10. Non-Goals (Reaffirmed)](#10-non-goals-reaffirmed)
- [11. Measurements and Open Items](#11-measurements-and-open-items)
- [12. End-to-End Encryption](#12-end-to-end-encryption)
- [13. Telegram Mini App](#13-telegram-mini-app)
- [14. Messages Read from Notifications](#14-messages-read-from-notifications)

The numbered decisions this file cites (D2, D8 and so on) are in
[`docs/DECISIONS.md`](docs/DECISIONS.md).

## Why Telegram and not WhatsApp

The forwarder phone is deployed where its owner can't reach it, so it
must run hands-off. The original design paired the phone as a WhatsApp
*linked device* (whatsmeow). That can't be hands-off: WhatsApp logs
linked devices out (main phone unused 14 days, linked device inactive
30 days, removal/reinstall/new phone, server-side enforcement),
periodically rejects old unofficial clients (e.g. 2026-06-09, fixed only
by a library update), and every re-link needs approval on the main phone
— for some accounts with a passkey a headless device can't provide. A
Telegram bot token never expires unless revoked, there is nothing to pair
or re-link, and the Bot API is official and stable. Bot chats are not
end-to-end encrypted, so the app encrypts every SMS itself (§12).

---

## 1. Toolchain

Toolchain versions were confirmed at scaffolding and are recorded here.
Per `AGENTS.md`, confirm with the user before changing them.

| Component                       | Version                   | Notes                                                              |
| ------------------------------- | ------------------------- | ------------------------------------------------------------------ |
| Gradle                          | 8.9                       | `gradle/wrapper/gradle-wrapper.properties`; daemon on JDK 21.      |
| Android Gradle Plugin           | 8.5.2                     | Aligned with Gradle 8.9.                                           |
| Kotlin                          | 2.0.20                    | Compose enabled via the Kotlin Compose Compiler plugin.            |
| Jetpack Compose BOM             | 2024.09.02                | Unifies `androidx.compose.*` artifacts.                            |
| compileSdk / targetSdk          | 34                        | No foreground service, so Android 15 FGS limits don't apply.       |
| minSdk                          | 31                        | Hard floor per `ProjectDescription.md`.                            |
| DataStore (Preferences)         | androidx.datastore 1.1.1  | Rules + config only.                                               |
| kotlinx-serialization-json      | 1.7.3                     | Rules JSON and Bot API requests/responses.                         |
| concurrent-futures-ktx          | 1.2.0                     | `await()` for the app-hibernation status check (§9).               |
| JUnit / coroutines-test         | 4.13.2 / 1.9.0            | Unit tests.                                                        |
| OkHttp MockWebServer            | 4.12.0                    | Test-only fake Bot API server.                                     |
| Mini App                        | HTML/CSS/JS, ES modules   | Static files, no build step, no npm packages (§13.1).              |
| `telegram-web-app.js`           | pinned copy, docs `?63`   | `miniapp/vendor/`, fetched 2026-10-01 from `telegram.org/js/`: 116,510 B, SHA-256 `3549138a7934039fe7dfd1291a4ee739bd2b705a614308053a8b08a87d85c451`. Never edited. |
| Node.js                         | ≥ 20                      | Mini App unit tests only: `node --test miniapp/test/*.test.js`.    |

The encryption (§12) adds no Android dependency: `javax.crypto`,
`java.security` and `java.util.Base64` ship with the platform.

The app uses only the core Material icon set (`material-icons-core`,
versioned by the Compose BOM). The two other icons it needs are defined
in `ui/AppIcons.kt`, so the full icon library is not in the APK.

Non-negotiable constraints on the toolchain:

- Delivery uses **only the official Telegram Bot API over HTTPS**, called
  in-process from Kotlin (`HttpURLConnection`). No native libraries, no
  embedded scripting runtime, no external process and no terminal in the
  Android app. The Mini App (§13) is a web page that the Telegram app
  itself runs; neither phone needs anything else installed.
- `compileSdk`/`targetSdk` may advance past 34, but `minSdk` stays at 31.
  Nothing may require an API newer than what the Pixel 8a ships with.

---

## 2. Module Layout

A single Gradle module (`:app`) produces one APK. The Mini App is a
separate static site in the same repository:

```
:app
├── src/main/kotlin/dev/smsforwarder/
│   ├── ui/            # Config Activity (two Compose screens: Setup and Rules) + setup checklist + rule editor dialog
│   ├── sms/           # SMS_RECEIVED BroadcastReceiver (the trigger) + Forwarder (the §6 pipeline, pure JVM)
│   ├── notify/        # Notification listener (the optional second trigger, §14) + its intake and de-duplication (pure JVM)
│   ├── rules/         # Rule engine (§5) + the editor's rule draft and its validation
│   ├── domain/        # Rule / Predicate / Sms models
│   ├── telegram/      # Bot API client, sender (retry policy), message format, delivery status
│   ├── crypto/        # Key parsing, key ID, AES-256-GCM payloads, splitting (§12)
│   ├── contacts/      # Contacts resolver for the sender-name rule
│   ├── persistence/   # DataStore wrappers (rules, config)
│   └── di/            # AppContainer (manual DI)
└── src/test/kotlin/dev/smsforwarder/{telegram,crypto,rules,domain,persistence,sms,notify,ui}/   # JVM unit tests
miniapp/               # Telegram Mini App, served as static files (§13)
testvectors/           # generate-crypto-v1.mjs and its output crypto-v1.json, shared by both test suites (§12.5)
package.json           # test-only: {"private", "type": "module"} and a "test" script; no dependencies, never deployed
tools/make-icon.py     # developer tool: makes the launcher icon PNGs from icon.jpeg; not part of the Gradle build
icon.jpeg              # the launcher icon's source picture; not in the APK
docs/DECISIONS.md      # the numbered design decisions (D1–D14) and defaults this file cites
docs/images/           # the README's screenshots
```

The forwarder phone gets the **release** build: signed with the owner's
key, not debuggable, without code shrinking. The keystore and its
passwords stay outside the repository (`SETUP.md`).

`testvectors/` is also a test-resource directory of `:app`
(`app/build.gradle.kts`), so the Kotlin tests load `crypto-v1.json` from
the classpath and Gradle re-runs them whenever a vector changes.

`telegram/`, `crypto/`, `rules/` and `domain/` have no `android.*`
imports, so they are unit-tested on the host, and neither does
`sms/Forwarder`, so the whole forwarding flow (§6) is tested there
against a mock Bot API. In `notify/`, `NotificationIntake` and
`RecentMessages` are pure JVM too; only `MessageNotificationListener`
touches Android. The rule engine gets
contacts through the `rules/ContactNameLookup` interface and takes the
time zone as a parameter; `RuleRepository` and `ConfigRepository` take their DataStores, so tests
use a temporary file.

The Config Activity shows two screens, each a tab of a bottom bar:

| Screen    | Holds                                                                                                                                                              |
| --------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| **Setup** | The status card with **Forward SMS**; the Telegram bot (token, Detect chat); encryption (Mini App URL, key, **Send test message**); the §9 checklist; the optional notification card (§14.5); Appearance. |
| **Rules** | The same status card; the rule list; **Add rule**.                                                                                                                 |

- A launch opens on **Rules** when setup is complete: the token, chat,
  Mini App URL and key are valid (§6 step 2) and §9 items 1–3 are done.
  An item the device doesn't have counts as done. Otherwise it opens on
  **Setup**.
- The §9 reminders (items 4–8), the contacts permission, the
  notification card (§14.5) and the **Forward SMS** switch don't count.
- The screen is decided once per launch. The splash screen stays up
  until the stored config and the checklist are known, so the app never
  opens on one tab and jumps to the other. A rotation keeps the
  selected tab.

---

## 3. Telegram Delivery Mechanism

**Decision: official Telegram Bot API, one bot, one private chat.**

- All calls are `POST https://api.telegram.org/bot<token>/<method>` with a
  JSON body, made from Kotlin with connect/read timeouts of ~4 s each.
- The bot token (issued by @BotFather) must match `<digits>:<[A-Za-z0-9_-]+>`;
  anything else is rejected before a request is made, which also keeps the
  URL path safe. The token is redacted from any error text.
- Methods used — nothing else:

  | Method        | When                     | Purpose                                                    |
  | ------------- | ------------------------ | ---------------------------------------------------------- |
  | `getMe`       | Setup (§4)               | Validate the token; show `@botname`.                       |
  | `getUpdates`  | Setup (§4), one-shot     | Find the owner's private chat id after they send `/start`. |
  | `sendMessage` | Every forward (§6), test | Deliver the encrypted SMS (§12), or the failure notice (§7). |

- `sendMessage` body for a forwarded SMS or the test message:

  ```json
  {"chat_id": 123456789,
   "text": "🔒 Encrypted SMS",
   "reply_markup": {"inline_keyboard": [[
     {"text": "Read", "web_app": {"url": "<miniapp_url>#m=<payload>"}}
   ]]},
   "link_preview_options": {"is_disabled": true}}
  ```

  - The text is a fixed plain-text notice (no `parse_mode`): "🔒 Encrypted
    SMS", or "🔒 Encrypted test message" (§4). It never contains SMS
    content.
  - The SMS travels only as ciphertext inside the button URLs (§12,
    §13.2): one `web_app` button per part, all in one row, labelled
    **Read** for a single part or **Part 1**, **Part 2**, **Part 3**.
    `web_app` buttons work only in a private chat between a user and the
    bot, which is the only chat used.
  - Link previews stay disabled, so Telegram never fetches a URL on the
    app's behalf.
- The failure notice (§7) is the same body without `reply_markup`.
- Response mapping: `ok: true` → success; `error_code` 429 → retry-after
  (seconds from `parameters.retry_after`); 401/404 → token rejected; 403 →
  the bot may not message the owner (blocked, or `/start` never sent);
  other 4xx → bad request (e.g. chat not found); 5xx, timeouts, DNS/TLS
  failures → network error.
- The app never processes incoming Telegram messages except the one-shot
  `getUpdates` during setup. No webhook, no long polling.

---

## 4. Setup Flow

Before the visit, from anywhere:

0. The owner publishes the Mini App's deployed files (§13.1) on a
   static HTTPS host under an address they will keep (§13.6), never the
   `miniapp/` folder itself, which also holds tests and tools. They
   generate the key (§12.1) and save it in a password manager. The APK to install must already use a
   confirmed `MAX_BUTTON_URL_LENGTH` (§11), because it can't change later.

Then once, in person, on the forwarder phone's Config Activity (the
**Setup** screen, §2):

1. In Telegram, the owner creates a bot with @BotFather (`/newbot`) and
   copies the token.
2. The owner pastes the token and taps **Save & check token** → `getMe`;
   the UI shows `@botname` or the error. Like the key, the token field
   is write-only (§12.1): once saved, it shows only "Token saved" and
   **Replace**.
3. The owner sends `/start` to the bot from their own Telegram account
   (bots can't start conversations) and taps **Detect chat** → one
   `getUpdates`; the newest update whose `message.chat.type == "private"`
   wins. Its id (fits in a 64-bit Long) and a display label ("First Last
   @username") are stored, and the label is shown so the owner can confirm.
   Telegram keeps pending updates for 24 hours.
4. The owner enters the Mini App URL (§13.6) and the key (§12.1); the
   screen then shows only "Key set · ID xxxxxxxx" and **Remove key**
   (§12.1). **Send test message** and **Forward SMS**
   stay disabled until the token, chat, URL and key are all set and
   valid; a **Forward SMS** left on with incomplete setup is shown as
   blocked, with the missing items.
5. **Send test message** sends a full-size encrypted test message (three
   full parts, §12.3) and shows the outcome. On their own phone, the
   owner taps **Part 1**: the Mini App asks for the key (the only time
   it does, §13.3) and an optional name for it, stores it and shows the
   test text. The key IDs on
   both phones must match. Opening **Part 3** too confirms that the
   longest URL arrives intact.
6. The owner completes the unattended-operation checklist (§9) and turns
   **Forward SMS** on.

There is no pairing or session: the token keeps working until the owner
revokes it in @BotFather, and the key until the owner removes it
(§12.1).

---

## 5. Rule Engine Semantics

**Decision: each rule matches `all` or `any` of its enabled predicates;
rules are OR'd together.** (`docs/DECISIONS.md` D3 and D4.)

This applies whenever one or more rules are configured and an SMS
arrives.

### 5.1 Rule definition

A **rule** is a named, user-editable object persisted via DataStore. A
rule has:

- `id` (stable)
- `enabled` (boolean)
- `predicates`: a list of ≥1 predicate objects (see §5.3), each with
  its own `enabled` flag. A stored rule with an empty list fails to
  decode (see §5.2 item 7).
- `match`: `"all"` or `"any"`. It was added after the first format, so
  a stored rule without it decodes as `"all"`.

### 5.2 Matching logic

For a single incoming SMS:

1. Rules are evaluated in the order they were created (oldest first).
2. A rule with `enabled === false` is skipped entirely. Disabled
   predicates within a rule are skipped too.
3. A rule with `match: "all"` **matches** when **every enabled
   predicate matches** the SMS. One with `match: "any"` matches when
   **at least one enabled predicate matches**.
4. A rule with **no enabled predicates never matches**, whichever its
   `match`.
5. The overall verdict is **OR over rules**: if **any** enabled rule
   matches, the SMS is forwarded. If none match, the SMS is ignored.
   The engine returns only this Boolean.
6. **No precedence between rules.** Side effects like duplicate
   forwarding are impossible because we forward at most once per SMS,
   not once per matching rule. Rule order is irrelevant to the verdict;
   it only matters for UI display and future prioritization work (kept
   in creation order so a future spec can add precedence without a
   migration).
7. **Unreadable rules fail closed.** If the stored rule list can't be
   decoded, no SMS is forwarded, nothing is logged, and the Config
   screen shows "Saved rules couldn't be read" with a **Reset rules**
   action (behind a confirmation) that deletes the stored list. Rule
   edits never overwrite unreadable data; only the reset does.

### 5.3 Predicate types

Each predicate matches on a single aspect of the SMS. The six types are
those listed in `ProjectDescription.md`; their exact match semantics:

| Type              | Matches when                                                                     | Notes                                                                                                                                                                                                                                                                                                                                                                                  |
| ----------------- | -------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `containsKeyword` | `sms.body.contains(keyword, ignoreCase = true)`                                  | Substring, case-insensitive. An empty or blank keyword never matches.                                                                                                                                                                                                                                                                                                                  |
| `fromNumber`      | normalized `sms.from` equals normalized configured number, ignoring case         | Both sides are stripped of `+`, whitespace, `-`, `(` and `)`; letters are kept, so alphanumeric sender IDs such as `MyBank` work (and don't match `MTN`). An empty normalized configured value never matches. National and +E.164 forms are **not** equal (`0825550100` ≠ `+27825550100`), so the UI says "enter it as the SMS shows it". The rule editor opens the phone keypad, with an **ABC** toggle to the letter keyboard for alphanumeric sender IDs.                                            |
| `regex`           | `Pattern.compile(pattern).matcher(body).find()`                                  | Default options, so it matches anywhere in the body. An empty or blank pattern never matches. An invalid pattern evaluates to false and never throws at match time. The rule editor shows the error and saves that predicate disabled, so it never applies until the pattern is fixed; the rule list flags it.                                                                                                                                                                         |
| `senderName`      | configured name equals the resolved contact display name for `sms.from`          | Requires READ_CONTACTS (§9). Comparison case-insensitive, trimmed. If contacts are unavailable or no match found, the predicate evaluates to **false**, not an error. The contact lookup uses the digits of `sms.from` and is skipped when there are none. For a message read from a notification (§14.3) the sender it shows is compared instead, with no contact lookup and no permission.                                                                                                                             |
| `timeWindow`      | the local time of `sms.timestamp` (device TZ) falls within the window on its day | Evaluated to the minute: 17:00:59 is inside `[…, 17:00]`. `startMinutes`/`endMinutes` are minutes since midnight; either outside 0..1439 ⇒ never matches. `days` are ISO weekdays (1 = Mon … 7 = Sun); values outside 1..7 are ignored, and an empty set never matches. `start ≤ end`: inclusive window on a configured day; `start == end` is a one-minute window. `end < start`: the window starts on a configured day and ends the next day, and the part after midnight belongs to the start day (Fri 22:00–02:00 with days = {5} matches Sat 01:00 but not Fri 01:00). |
| `forwardAll`      | always matches                                                                   | Intended as the only predicate on a catch-all rule. In a `match: "all"` rule it changes nothing; in a `match: "any"` rule it makes the whole rule match.                                                                                                                                                                                                                               |

Disabled predicates inside an enabled rule are simply not considered,
so a rule can have a "library" of predicates where the user toggles
which ones apply.

### 5.4 Non-goals for the engine

- No negation, no regex-on-sender, no per-message rate limiting in v1.
- No re-evaluation: a rule set is evaluated once per SMS, at receipt.
- No persistence of evaluation outcomes (no logs, no history).

---

## 6. Forwarding Flow

When the manifest-declared receiver gets `SMS_RECEIVED` (Android starts
the process if needed):

1. Build an in-memory SMS object `{ from, body, timestamp }` from the
   intent's PDUs (multipart messages are joined).
2. If **Forward SMS** is off, or the token, chat id, key (§12.1) or Mini
   App URL (§13.6) is missing or invalid → drop.
3. Run the rule engine (§5) against it.
4. If no rule matches → return immediately. Nothing is persisted, no
   notification.
5. Compose the plaintext with `MessageFormatter` — fixed v1 template
   `SMS from <sender>\n<local ISO timestamp>\n<body>` — and split it into
   at most three parts that fit the URL budget, repeating the first two
   lines in each part (§12.3–§12.4). The timestamp is device-local, in
   the `DateTimeFormatter` pattern `uuuu-MM-dd'T'HH:mm:ss` (seconds
   always shown). The old 4096-character cap no longer applies: it was
   Telegram's limit for message text, and the text is now a fixed
   notice.
6. Encrypt each part (§12.2) and send **one** `sendMessage` to the
   configured chat with one button per part (§3), with the retry policy
   of §7.
7. Record the outcome in the in-memory `DeliveryStatus` shown by the
   Config screen: sent; failed (with the reason); or rejected by
   Telegram, with the failure notice (§7) sent or failed. It holds no
   SMS content and is never persisted. Nothing is logged per SMS: no
   outcome, no rule, no exception text; an unexpected error only
   records a generic failure.

The receiver holds the broadcast with `goAsync()` for at most ~9 s (the
system allows ~10 s). The work runs in the process-wide coroutine scope,
so a send still in flight at that point may finish afterwards.
WorkManager is not used because it would write the SMS to disk.

A message read from a notification (§14) is the same in-memory object,
with its `source`. It first waits out §14.4, which keeps an SMS and the
notification about it from both being forwarded, and then goes through
steps 2–7 unchanged. In step 5 the first line names its source (§14.3).

All forwarded traffic goes to **one destination only**: the owner's
private chat with the bot.

---

## 7. Send-Failure Behavior

**Decision: at most one quick in-memory retry, then drop. No buffering.**

- Network error (timeout, DNS, TLS, 5xx, or any unexpected exception
  from the HTTP stack) → wait 1 s, retry once.
- 429 with `retry_after` ≤ 3 s → wait, retry once; longer → give up.
- 401/404 (token), 403 (bot blocked / no `/start`), other 4xx → no retry.
- A 400 for an encrypted message (for example Telegram rejecting a
  button URL) → send one **failure notice** instead: `⚠️ An SMS arrived
  but couldn't be delivered (Telegram rejected the encrypted message).`
  It has no buttons and no SMS content and is not retried. It exists so
  the owner learns of a failure that would otherwise stay on an
  unattended phone. This applies whenever the final result is a 400,
  including after a retried network error or short 429, and to the
  setup test as well. The status line says whether the notice went
  out.
- A send that still fails is **dropped**: the SMS is never queued, written
  to disk, or replayed. The failure shows in the Config screen's status
  line (memory only).
- There are no sessions to lose. The only states that stop forwarding
  are: switch off, token revoked, bot blocked, key or Mini App URL
  missing, Telegram rejecting encrypted messages (each then produces a
  failure notice), no network, phone off, and a reboot until the phone
  has been unlocked once (§9 item 4).

Rationale: we cannot reliably buffer without persisting SMS content,
which the project's non-goals forbid.

---

## 8. Persistence Model

Only DataStore (Preferences), two files:

| Store  | Contents                                                                                               | Lifetime                        |
| ------ | ------------------------------------------------------------------------------------------------------ | ------------------------------- |
| rules  | Rule list (JSON).                                                                                      | App data; cleared on uninstall. |
| config | `forwarding_enabled`; `telegram_token`; `telegram_chat_id`; `telegram_chat_label`; `encryption_key` (§12.1); `miniapp_url` (§13.6); UI prefs (`theme`: `system`, `light` or `dark`; anything else means `system`). | App data; cleared on uninstall. |

What is **not** persisted, per `ProjectDescription.md` non-goals:

- SMS message content, sender, or timestamp (inbound or forwarded).
- Forwarding outcomes, logs, history, counts, last-seen.
- Any buffer / retry queue.
- Encrypted payloads.
- What the notification reader remembers (§14.2, §14.4): the time of the
  newest message handled per conversation, and SHA-256 marks of recent
  texts. Both are in memory only and hold no text.

Config values are re-validated whenever they are read for forwarding
(§6 step 2), so a stored value that is missing or invalid fails closed:

- `encryption_key`: written only from a parsed key (§12.1), as 64
  lowercase hex digits; it must parse as a key when read. Only its key ID
  ever leaves the repository for the UI.
- `miniapp_url`: written only after the §13.6 checks, and checked again
  when read.
- `telegram_token` must match the §3 token format.
- `forwarding_enabled` can be set to true only while all of the above and
  `telegram_chat_id` are valid. A `true` stored by an earlier build with
  incomplete setup is kept but doesn't forward. Removing the key
  (§12.1) sets it to false in the same write.

Backups are disabled (`android:allowBackup="false"`) and the backup /
data-extraction rules exclude `files/`, so the bot token and the
encryption key stay out of cloud backups and device transfers.

On the owner's phone the Mini App stores only the keys and their names,
in Telegram's `SecureStorage` (§13.3): one `key_<keyId>` item per key,
at most 9, and one `names` item that lists key IDs and names and never
holds a key. It never stores SMS content, decrypted or not, and uses no
other storage.

---

## 9. Permissions, Lifecycle & Unattended Operation

| Permission                             | Why                                                        | When requested                                                                                                   |
| -------------------------------------- | ---------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------- |
| `RECEIVE_SMS`                          | Receive `SMS_RECEIVED`                                     | Runtime, at first launch and from the setup checklist.                                                           |
| `READ_CONTACTS`                        | `senderName` predicate (§5.3)                              | Runtime, only when the user asks. App works without it; the rule simply evaluates to false.                      |
| `INTERNET`                             | Bot API calls (§3)                                         | Install time.                                                                                                    |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Network access during Doze / App Standby while unattended  | From the setup checklist.                                                                                        |
| Notification access (a special access) | Read the messaging app's and WhatsApp's message notifications (§14) | Optional. From the Setup screen's notification card, or over adb (§14.5).                               |

Lifecycle:

- There is **no long-running service**. The manifest receiver is the
  trigger; Android starts the process for each SMS — also after reboots
  and process death. The Config Activity is only for setup and rules.
- `SMS_DELIVER` is not used: it only reaches the default SMS app.
- The one exception to "no long-running service" is the optional
  notification listener of §14 (`docs/DECISIONS.md` D13). Android binds
  it while notification access is granted, and keeps the app's process
  alive for it. It only answers Android's callbacks: no polling, no
  foreground service, no work of its own between messages.

Unattended operation — the one-time on-site checklist (the Setup screen
shows live status for the first three). "Unattended" means that nobody
operates or maintains the app after setup; the phone itself is in
everyday use by someone who doesn't operate the app
(`docs/DECISIONS.md` D12):

1. `RECEIVE_SMS` granted. On Android 15+, sideloaded apps are blocked
   until App info → ⋮ → **Allow restricted settings** (shown after the
   first permission attempt).
2. Battery → **Unrestricted** (keeps network access in Doze / App Standby).
3. **Pause app activity if unused** → off. Implicit broadcasts like
   `SMS_RECEIVED` don't count as use, so after a few months Android would
   hibernate the app and reset its SMS permission.
4. **The screen lock stays on** (`docs/DECISIONS.md` D12): the forwarder
   can be a phone in everyday use, not a spare one. After a reboot, SMS
   are not delivered to apps until the phone is unlocked once, so
   nothing is forwarded until then. That is accepted for a phone that
   is unlocked every day. **No SIM PIN** where it can be
   avoided: it blocks the SIM entirely until it is entered.
5. Bot token, chat, Mini App URL and key set; the full-size test
   message decrypted in the Mini App with matching key IDs (§4);
   **Forward SMS** on.
6. Don't force-stop the app: a force-stopped app gets no broadcasts until
   it is opened again.
7. Two-step verification is on for the owner's Telegram account:
   whoever takes over the account can get the bot token from @BotFather
   (§10).
8. The Mini App's address stays the owner's (§13.6): the hosting
   account is kept, and a domain of their own is on auto-renew. A
   `workers.dev` name has no domain to renew.

Optional, for messages that don't arrive as SMS: notification access
and, on Android 15 and later, the one-time-code app-op (§14.5). The
Setup screen shows the state of both.

---

## 10. Non-Goals (Reaffirmed)

Carried in spirit from `ProjectDescription.md`; restated here because
they constrain the mechanisms above:

- Forwarded SMSs go **only** to the owner's private chat with the bot,
  and only as ciphertext (§12).
- **No SMS, call, or forwarding history is persisted** — only rules and
  configuration.
- **No polling.** Triggering is event-driven via the SMS receiver, and
  via Android's notification callbacks when the owner turns that on
  (§14).
- No other channel ever carries SMS content. The same holds for every
  message read from a notification.
- **Only two apps' notifications are read** (§14.1): the default
  messaging app's and WhatsApp's. Notification access covers every
  app's notifications, so the listener drops all others on their package
  name, before reading anything in them.
- **Trust model (§12–§13).** Telegram's servers, and anyone who can read
  the chat, see only ciphertext plus metadata: when a message arrived,
  its length rounded up to the next 256 bytes, how many parts it has,
  and the key ID. Not protected:
  - a compromised receiving phone or Telegram app, or whoever controls
    the Mini App's host or hostname (§13.6);
  - anyone who can post as the bot (Telegram itself, or whoever holds
    the bot token) and gets the owner to open a fake **Read** button,
    whose page can read the key from `SecureStorage`. That includes
    quietly swapping the buttons on earlier messages
    (`editMessageReplyMarkup`) or setting a menu button
    (`setChatMenuButton`).

  So treat the bot token like the key: it lives only on the forwarder
  phone and in the owner's @BotFather chat, protected by two-step
  verification (§9).

---

## 11. Measurements and Open Items

One item is open: **Message format**, at the end of this section, a
deferred feature. The first two items are resolved and are kept as the
record of what was measured: §4, §12.4, §13.2 and §13.3 rely on the
first, §14 on the second.

- **Button URL limit and client behavior: resolved (2026-11-15).** These
  were measured with a test bot and the owner's phone, using a probe
  page served with the §13.5 CSP and the vendored script (§1):

  | Check | Result |
  | ----- | ------ |
  | Client | Telegram for Android, `WebApp.version` 9.6, `platform` `android`. Telegram Web (`platform` `web`, 9.6) was checked too. |
  | Bot API limit | Telegram sets no limit per URL. It rejects the whole message with `400 Bad Request: reply markup is too long` once the reply markup is about 10 KB (≈ 9,980 bytes of JSON). |
  | Longest URL accepted, 1 button | 9,909 characters |
  | Longest URL accepted per button, 3 buttons | 3,272 characters |
  | `#m=` hash on the phone | Intact at 2048 and at 3000 characters. The length and SHA-256 of `m` matched the sent values, and Telegram's script left `location.hash` unchanged. |
  | Several buttons | Each button opened its own `m`. |
  | URL normalization | Telegram adds `/` to a URL with no path (`https://host#m=…` opens as `https://host/#m=…`), with `m` unchanged. So §13.6 requires a path. |
  | `SecureStorage` after a launch from an inline button (Android) | Works: `setItem` → `true`, `getItem` → the value, `removeItem` → `true`. After the remove, `getItem` returned the **string** `"null"`, not `null` (see §13.3). `canRestore` was never true, so `restoreItem` wasn't tested. |
  | `SecureStorage` on Telegram Web | `UNSUPPORTED`: Telegram Web has no secure storage. §13.6 supports only the mobile clients. |

  **Chosen: `MAX_BUTTON_URL_LENGTH` = 3000** (owner, 2026-11-15). It is
  the cap from `MAX_PARTS × MAX_BUTTON_URL_LENGTH ≤ 9 KB`, and 3 × 3000
  arrived intact. A full three-part message's markup is about 9.1 KB, so
  it stays about 0.8 KB under today's limit. The value can't change
  after install. The full-size test message of §4 step 5 checks the
  hash and `SecureStorage` again on site.

  **Pre-flight (2026-11-15/16), with the real pipeline.** The opt-in
  `PreflightProbe` (CLAUDE.md) sent messages built by the production
  classes (`MessageFormatter`, `EncryptedMessageBuilder`,
  `TelegramSender`, `TelegramClient`) to the test bot, and the owner
  opened them in the published Mini App (§13.6) on Telegram for Android.
  A debug build on a Pixel 8a emulator (API 37) then ran the whole
  receiver path. `MAX_BUTTON_URL_LENGTH` = 3000 is final.

  | Check | Result |
  | ----- | ------ |
  | Full-size test message (`testParts`) | 3 parts, button URLs 3000/3000/3000 → `Sent`. Part 1 asked for the key once; the Mini App showed key ID `11ab8789` (the test key) and Copy worked. Part 3 was intact and ended in `…`. Key → Back worked. |
  | Short SMS (a 6-digit code, URL-looking text, accents, Greek, CJK, 🙏🏽) | 1 part, button **Read**, URL 440 → `Sent`; the text was correct and the URL in it wasn't clickable. |
  | Long SMS (3,190-byte multibyte body) | **Part 1** / **Part 2**, URLs 3000/1806 → `Sent`; the parts were consistent. |
  | Rejected send (three 3,600-char URLs, test code only) | `Rejected(Bad Request: reply markup is too long)`; the §7 failure notice arrived as plain text without buttons. |
  | Theme | The page followed Telegram's light and dark theme. |
  | `SecureStorage` quota (§13.3) | The 11th distinct key gave exactly "This phone already stores 10 keys: forget one first" (the limit and the text at that time; §13.3 and §13.4 have today's). Re-adding a stored ID worked. Forget of an absent ID said "No key … is stored"; cancel and confirm worked; after Forget the ID read as missing again and reopening Part 1 asked for the key. |
  | `restoreItem` | Still untested: `canRestore` was never true on the owner's phone (it needs a reinstall or a new device). |
  | Emulator: receiver path | Config screen set up by hand (token, Detect chat, Mini App URL, key, SMS permission, battery unrestricted, a keyword rule). `adb emu sms send` with a matching body → "Last send OK" and the message decrypted in the Mini App on the owner's phone. A non-matching body sent nothing. With **Forward SMS** off (status "Paused") a matching body sent nothing; the switch turned back on to "Forwarding". |
  | Emulator: Config screen | Token and key are write-only: **Replace** opens an empty password field with no suggestion strip; a malformed token and a 63-digit key were refused with the §12.1 texts and Cancel kept the stored values; the checklist rows were all green; Appearance switched light/dark/system; the rule editor kept its draft across a rotation. The landscape dialog leaves the cutout strip uncovered (cosmetic, from Step 12). |
  | Emulator: logcat | After the run, `logcat -d` held no SMS text, no key, no key ID and no token. |

  **Storage behaviour found while re-checking (2026-11-16).** With the
  key list of §13.3 published, the owner's phone showed
  "No keys listed yet" and refused every new key as "storage full",
  with one key stored. The cause was read from Telegram for Android's
  public source (`BotWebViewContainer.setStorageKey`, `BotStorage.setKey`
  and `getKey`, `master` on 2026-11-16), and it matches the `"null"`
  reading in the first table. The source revision wasn't matched to the
  Telegram version on the phone.

  | Call | What Telegram for Android does |
  | ---- | ------------------------------ |
  | `removeItem` | Telegram's script sends it as a save with `value: null`. The client reads the value with `optString`, gets the text `"null"` and stores that. The item isn't deleted, so it still counts towards the 10 items. |
  | `setItem` | `QUOTA_EXCEEDED` when the save would make an 11th item name, removed ones included. Overwriting an item, removed or not, is fine. The pre-flight quota test wrote the test key and 9 quota keys, which used all 10 places of the test bot on that phone, so `names` couldn't be created. |
  | `getItem` | `optString` again: `""` for an item never stored and `"null"` for a removed one, never `null`. `can_restore` is sent only for `null`, so `restoreItem` can't be reached on this client. |
  | `clear` | Replaces the stored object with an empty one. It is the only call that frees places. A failure is answered with the same `secure_storage_cleared` event as a success. |

  Hence §13.3's **Erase all keys** (`docs/DECISIONS.md` D11), the reworded
  storage-full text and the read-back after `clear`.

  **Re-check after the key list was added (2026-11-16).** The
  Mini App was published twice to the same Worker (§13.6): first with
  the key list, then with **Erase all keys**. Each time `verify.sh`
  printed ALL PASS and headless Chrome requested only the six page
  files, with no CSP violation. The owner then ran these checks on
  Telegram for Android with the test bot, and a debug build ran on the
  Pixel 8a emulator (API 37). All passed.

  | Check | Result |
  | ----- | ------ |
  | Earlier messages | Part 1 of an earlier test message opened without asking for a key (key ID `11ab8789`, stored before keys had names). The SMS and the test message sent by the emulator's new build opened too; the URL in the SMS wasn't clickable. |
  | A key that isn't listed | The key screen showed "No keys listed yet". The test key was forgotten by its typed ID: "Forgot the key with ID 11ab8789". |
  | A storage full of forgotten keys | A key new to the phone was refused with the storage-full text of §13.4, with no key stored and none listed. |
  | **Erase all keys** | Cancel changed nothing. Confirmed: "Erased all keys on this phone", and keys could be added again. |
  | Entry with a name | Reopening the message asked for the key for ID `11ab8789`; with a name typed, the message opened and the key was listed under that name. |
  | Names | A key added with a name was listed under it (`Saved "Home phone" (ID xxxxxxxx)`). One added with the name left blank became "Key 1". |
  | The 9-key limit | Nine keys were listed; the tenth was refused with the storage-full text. |
  | Forget from a row | Cancel kept the row; confirm removed it. A new key was then still refused: the forgotten key kept its place, as the table above says. After **Erase all keys** the test key was entered again and is listed. |
  | Emulator: screens (§2) | An update install with complete setup landed on Rules; a fresh install on a second emulator landed on Setup. A rotation kept the selected tab and an open rule draft. Both tabs were checked in light and dark. |
  | Emulator: **Remove key** (§12.1) | Cancel kept the key. Confirm gave "Not set up. Missing: encryption key." with the switch off and disabled, and a matching SMS sent nothing. Saving a key gave "Key set · ID 11ab8789" and "Paused" with the switch still off, and a matching SMS sent nothing. With the switch on, a matching SMS gave "Last send OK", and **Send test message** gave "Test message sent". |
  | Emulator: logcat | No SMS text, key ID or token, and nothing from the app. The key appeared once, in adbd's own record of the test tooling's `adb shell input text` command, never from the app. |
- **Messages that don't arrive as SMS: resolved (2026-12-14).** Found
  during an on-site install: a test message sent from another phone
  arrived as an RCS chat and was not forwarded. These were measured on
  a Pixel 8a emulator (Android 17, API 37; Google Messages as the
  default messaging app; Android System Intelligence as the notification
  assistant) with `adb emu sms send` and a debug build:

  | Check | Result |
  | ----- | ------ |
  | Plain code SMS ("Your OTP is …") | `SMS_RECEIVED` was delivered to the app (target API 34). |
  | Code SMS whose last line is `@example.com #<code>` (WebOTP format) | `SMS_RECEIVED` went to the messaging app only, **not** to this app. The messaging app's notification appeared at once, with the whole text. |
  | Code SMS ending in a made-up 11-character app hash | Delivered to the app. A hash of an installed app wasn't tested. |
  | The messaging app's notification | Category `msg`; a `MessagingStyle` with one entry per unread message (`sender`, `text`, `time`). An unknown sender is shown as its number. One notification per conversation, plus a group summary without text. The system marked every code text as sensitive. |
  | Default-app lookup | `Telephony.Sms.getDefaultSmsPackage` returned null until the manifest got its `smsto:` `<queries>` entry (§14.1). |
  | Code notification, app-op at its default | The listener was called, but the text was hidden and no rule matched. An ordinary text with the same rule word was forwarded. |
  | App-op allowed, listener not rebound | Still hidden. |
  | App-op allowed, listener rebound | Forwarded, about 6 s after the SMS (the 5 s wait of §14.4). |
  | Plain SMS with both triggers on | Forwarded once: the SMS path sent it and the notification path dropped it. |
  | WebOTP-format SMS with both triggers on | No SMS broadcast reached the app; the message was forwarded from the notification. |
  | Two messages in one conversation | Two forwards. The second notification listed both messages and gave only the new one. |
  | A `MessagingStyle` notification of another app, with a matching text | Not read; nothing forwarded. |
  | `logcat` | No message text from the app's process. |

  Not measured there: WhatsApp (it can't run on the emulator, so its
  part is unit-tested with made-up notifications), a real RCS message, a
  reply typed from the notification, and whether Android hands a
  withheld SMS over after the three hours.

  **On a real phone (2026-12-14).** A Pixel 8a (Android 17, API 37),
  the release build, updated from 1.0.1 over adb. "Seen" means read
  from the phone over adb; "reported" means the owner saw it in
  Telegram.

  | Check | Result |
  | ----- | ------ |
  | Update install | Seen: the token, key, rules, permissions and battery settings were kept. |
  | The two adb commands of §14.5 | Seen: both were accepted on the release build, and the listener was live. Turning notification access off and on was enough to put the app-op into effect. |
  | RCS chat message that matches a rule | Reported: forwarded once, first line "Message from". The text held a code, so the app-op works on the phone. |
  | RCS chat message that matches no rule | Reported: nothing. |
  | WhatsApp message that matches a rule | Reported: forwarded once, first line "WhatsApp from". It held a code too. |
  | WhatsApp message that matches no rule | Reported: nothing. |
  | SMS whose last line is `@example.com #<code>` | Seen: Android sent `SMS_RECEIVED` only to a list of system packages, not to the app. Reported: the message was forwarded from the notification. |
  | Plain code SMS | Seen: `SMS_RECEIVED` was delivered to the app, next to a restricted copy for the system list. Reported: forwarded once, first line "SMS from" with the number. |
  | After a restart and one unlock | Seen: notification access and the app-op were still in place, the listener was live again, and `SMS_RECEIVED` reached the app. Reported: an SMS and a WhatsApp message were both forwarded. |
  | Wi-Fi and mobile data off | Reported: an SMS was not forwarded, and the status line showed "Can't reach Telegram". |
  | **Forward SMS** off | Reported: neither an SMS nor a WhatsApp message was forwarded; the switch was turned back on. |
  | `logcat` | Seen: no test text in the lines from the app's process. |

  Not checked on the phone: a reply typed from a notification, a muted
  chat, and whether Android hands the withheld SMS over after three
  hours (the app then drops it, §14.4, as long as its process was not
  restarted in between).

  One thing to know when testing: a text sent between two phones that
  both use RCS chats travels as RCS even when it looks like an SMS. The
  phone's broadcast history (`dumpsys activity broadcasts history`,
  whose extras are stripped) shows whether an SMS really arrived.
- **Message format** (§6 step 5, §12.3). v1 uses the fixed three-line
  template, now as the plaintext inside the ciphertext; a richer
  template is deferred to a future spec (see the §11 marker in
  `MessageFormatter.kt`).

No other architecture-level decisions are open.

---

## 12. End-to-End Encryption

**Decision: AES-256-GCM with one owner-generated key, entered once on
each phone.** Every forwarded SMS is encrypted on the forwarder phone
before it is sent, and only the Mini App (§13) on the owner's phone
decrypts it. Telegram carries ciphertext only.

### 12.1 The key

- A random 256-bit key that the owner generates outside the app (for
  example `openssl rand -hex 32`) and keeps a copy of in a password
  manager. The apps never generate or transmit a key, and never show
  one once it is saved.
- Entered as **64 hex digits**. ASCII space, tab, CR, LF and `-` are
  ignored and case doesn't matter; the key is stored as 64 lowercase hex
  digits. Only ASCII `0-9a-fA-F` counts as a digit: other whitespace
  (such as a no-break space) and non-ASCII digits (such as fullwidth
  ones) are rejected with an error, like anything else.
- **Key ID**: the first 4 bytes of SHA-256 over the 32 raw key bytes
  (not the hex text), shown as 8 hex digits in the Config Activity and
  in the Mini App. Matching IDs confirm both phones hold the same key.
  The ID is in every payload (§12.2), so the Mini App can tell a
  different key from a damaged message. It reveals nothing useful about
  the key. A name given to a key in the Mini App (§13.3) is only a label
  on that phone: the ID is what identifies a key.
- The forwarder stores the key as `encryption_key` in the config store
  (§8), out of backups like the bot token. The field is write-only:
  once saved, the screen shows only "Key set · ID xxxxxxxx" and
  **Remove key**. The forwarder holds one key, with no name.
- Both secret fields, the bot token and the key, are write-only and use
  a password keyboard with suggestions, autocorrect and personalized
  learning off (`IME_FLAG_NO_PERSONALIZED_LEARNING`), so the keyboard
  never learns them. A typed value is held only in memory and cleared
  once saved.
- **Fail closed**: without a valid key and Mini App URL (§13.6), the
  receiver drops every SMS (§6) and **Forward SMS** can't be switched
  on. Nothing is ever sent unencrypted.
- **Changing the key** means removing the old one, then entering the
  new one on both phones, which needs a visit to the forwarder phone:
  - **Remove key** asks first: "Remove the key? Forwarding stops.
    Messages already sent stay readable in the Mini App."
  - Removing deletes the key and turns **Forward SMS** off in one
    write. The key field is then shown again with **Save key**.
  - Saving the new key doesn't turn forwarding back on: the owner sends
    the test message (§4 step 5), then turns the switch on.
  - The Mini App keeps earlier keys (§13.3), so older messages stay
    readable.

### 12.2 Payload format (v1)

Each part (§12.4) is encrypted on its own:

```
header  = version (1 byte, 0x01)
        ‖ keyId   (4 bytes, §12.1)
        ‖ part    (1 byte, 1-based)
        ‖ parts   (1 byte)
nonce   = 12 bytes from SecureRandom, new for every part
padded  = plaintext ‖ 0x80 ‖ 0x00 …        (padding, below)
payload = header ‖ nonce ‖ AES-256-GCM(key, nonce, padded, aad = header)
```

- AES-256-GCM with a 128-bit tag appended to the ciphertext
  (`ciphertext ‖ tag`, which is what both `javax.crypto` and Web Crypto
  produce and expect). The header is the additional authenticated data,
  so no header field can be changed without decryption failing.
- `1 ≤ part ≤ parts ≤ 3`; anything else is rejected.
- **Padding** hides the exact length. After the plaintext come one
  `0x80` byte and then `0x00` bytes, up to `min(roundUp(len + 1, 256),
  budget)` bytes in total, where `len` is the plaintext length and
  `budget` the part budget of §12.4. The Mini App strips the trailing
  zeros and the `0x80`, and rejects the payload if that byte is missing.
- Overhead: 7 (header) + 12 (nonce) + 16 (tag) = **35 bytes**.
- The payload is encoded as **base64url without padding** (RFC 4648 §5),
  so it goes into a URL unescaped.
- Random 96-bit nonces are safe far beyond this app's volume; GCM's
  limit is 2³² messages per key.
- **v1 is permanent.** The forwarder phone can't be updated remotely, so
  the Mini App must decode v1 for as long as any forwarder produces it.
  A future format gets a new version byte, and the Mini App rejects
  versions it doesn't know.

### 12.3 What is encrypted

Each part's plaintext is UTF-8 text: the v1 template of §6 step 5, with
its first two lines repeated in every part.

```
SMS from <sender>
<local ISO timestamp>
<this part's share of the body>
```

- Repeating the sender and time makes each part readable on its own, and
  makes it obvious if parts of different SMSs are ever mixed.
- For a message read from a notification the first line names its
  source instead: `Message from <sender>` or `WhatsApp from <sender>`
  (§14.3).
- The timestamp is device-local, `uuuu-MM-dd'T'HH:mm:ss` (for example
  `2026-11-15T10:14:00`).
- The sender line stays one line and short: CR and LF become spaces, and
  a sender longer than 64 code points is cut to 63 plus `…`, so a
  pathological sender can't use up the budget.
- Unpaired UTF-16 surrogates in the sender or body become U+FFFD before
  any byte counting, so every part is valid UTF-8.
- The test message (§4) starts with the line `SMS Forwarder test
  message` instead of `SMS from <sender>`, then the timestamp, then
  filler text that repeats the fixed phrase `Test ✓ é 中文 😀 — ` past
  three parts' worth of bytes, so part 3 is always cut (§12.4). The
  setup test therefore sends the largest message the forwarder can
  produce. (Greedy filling can leave up to 3 bytes unused, so when the
  budget is ≡ 1–3 mod 256, which at L = 3000 means Mini App URLs of
  216–218 characters, a part pads to one 256-byte bucket below the
  budget.)
- Code: `MessageFormatter.smsParts` / `testParts` build the header, and
  `crypto/PartSplitter` does the splitting of §12.4.
- Nothing from the SMS appears outside the ciphertext: the visible
  Telegram text is a fixed notice (§3).

### 12.4 Size budget and long SMS

A payload travels inside a button URL, `<miniapp_url>#m=<payload>`
(§13.2), so the URL length bounds the plaintext.

- Every button URL is at most `MAX_BUTTON_URL_LENGTH` = **3000**
  characters, the value measured and chosen in §11.
  `MAX_PARTS × MAX_BUTTON_URL_LENGTH` must also stay ≤ 9 KB, under the
  ~10 KB limit on a message's reply markup.
- The padded plaintext of each part must fit this budget, where `url` is
  the configured Mini App URL (ASCII, §13.6):

  ```
  budget = floor((MAX_BUTTON_URL_LENGTH − len(url) − 3) × 3 / 4) − 35
  ```

  3 is for `#m=`, ×3/4 converts base64url characters to bytes and 35 is
  the overhead. Example: a 45-character URL leaves 2952 characters,
  which hold 2214 bytes of payload, so the budget is **2,179 bytes**
  (1,465 bytes at the earlier default of 2048).
- The two header lines plus the part's share of the body must fit in
  `budget − 1` bytes, leaving room for the `0x80` byte. A longer body is
  split at code-point boundaries (never inside a UTF-8 sequence or a
  surrogate pair) into at most `MAX_PARTS` = **3** parts, filling each
  part greedily. If it still doesn't fit, part 3 is cut and ends with
  `…`, counted inside its budget. Sizes are always UTF-8 bytes. The
  header must leave at least 4 bytes for the body (room for `…` and any
  one code point); real headers are far below that.
- All parts go in **one** Telegram message, one button per part (§3), so
  a send is all-or-nothing and the retry policy of §7 applies once.
- With a 2,179-byte budget, a standard long SMS (up to 10 segments:
  1,530 GSM-7 characters, or 670 UCS-2 characters, which take at most
  about 2,010 UTF-8 bytes) usually fits in one part, and needs at most
  two.

### 12.5 Implementations and test vectors

| Side      | Code                  | Primitives                                                                                                                                                                  |
| --------- | --------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Forwarder | `crypto/` (pure JVM)  | `javax.crypto.Cipher` `AES/GCM/NoPadding`, `SecureRandom`, `MessageDigest` SHA-256, `java.util.Base64` URL encoder without padding. The nonce source is injectable for tests. |
| Mini App  | `miniapp/crypto.js`   | Web Crypto: `importKey("raw", …, "AES-GCM", false, ["decrypt"])`, so the key can't be exported; `decrypt` with `additionalData` = header and `tagLength` 128; `digest("SHA-256")` for the key ID. |

Both sides test against the same vectors in `testvectors/crypto-v1.json`:
valid payloads (one part, three parts, padding at bucket edges) and
invalid ones (wrong key, flipped bit, bad padding, bad part numbers,
unknown version, bad base64url). The vectors come from fixed keys and
nonces and must pass on both sides.

- **Generator.** `testvectors/generate-crypto-v1.mjs` (Node ≥ 20,
  `node:crypto` only) writes `crypto-v1.json`. It shares no code with
  either implementation, asserts the key-ID anchors (`00…00` →
  `66687aad`, `000102…1f` → `630dcd29`, confirmed with `openssl`) and the
  budgets of §12.4, and checks every vector with its own strict decoder.
  `node testvectors/generate-crypto-v1.mjs --check` regenerates in memory
  and fails unless the file is byte-identical. The file is never edited
  by hand. Each nonce is derived from its vector's unique name, so adding
  a vector leaves every existing one unchanged.
- **Permanent.** Existing vectors are part of the v1 contract: new ones
  may be added, existing ones are never changed or removed.
- **Contents.** `keys`, `keyParsing` (inputs that parse, with their
  stored form, and inputs that must be rejected), `budgets`, `valid`
  (key, nonce, part, parts, budget, plaintext as text and hex, padded
  length, header and payload), `invalid` (key, payload and error code),
  `errorOrder` and `errorMessages`.
- **Error codes**, checked in this order; the first failing check wins:

  | # | Code             | Condition                                                                                              |
  | - | ---------------- | ------------------------------------------------------------------------------------------------------ |
  | 1 | `badBase64`      | A character outside `[A-Za-z0-9_-]` (including `=`), an empty payload, length ≡ 1 (mod 4), or non-canonical trailing bits |
  | 2 | `unknownVersion` | The first byte isn't `0x01`                                                                            |
  | 3 | `tooShort`       | Fewer than 36 bytes (the 35-byte overhead plus at least one padded byte)                               |
  | 4 | `badPart`        | `1 ≤ part ≤ parts ≤ 3` fails                                                                           |
  | 5 | `keyMismatch`    | The payload's key ID isn't the key's ID                                                                |
  | 6 | `authFailed`     | GCM authentication fails                                                                               |
  | 7 | `badPadding`     | After stripping trailing `0x00` bytes, the last byte isn't `0x80`                                      |
  | 8 | `badUtf8`        | The plaintext isn't valid UTF-8 (strict: no surrogates, overlongs or truncated sequences)              |

- **Messages** (§13.4): `badBase64`, `tooShort` and a missing `m` →
  "This message link is incomplete"; `unknownVersion` → "Made by a newer
  SMS Forwarder: update the Mini App"; `badPart`, `authFailed`,
  `badPadding`, `badUtf8` → "Can't decrypt: this message is damaged or
  was altered"; `keyMismatch` → "No key for ID xxxxxxxx on this phone"
  (`{keyId}` in the vectors).
- The forwarder only encrypts. The Kotlin tests check the error codes
  with a test-only reference decoder (`src/test/.../crypto/ReferenceDecoder.kt`).

---

## 13. Telegram Mini App

**Decision: a static web page, run by Telegram on the owner's phone,
that keeps the key in Telegram's `SecureStorage`.** It is the only
place a forwarded SMS is ever decrypted.

### 13.1 Files and dependencies

`miniapp/`, served as-is with no build step:

| File                         | Role                                                                                                                   |
| ---------------------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `index.html`                 | The single page, with the CSP of §13.5. Loads `style.css`, then `quiet.js`, the vendored script and `app.js` (a module), in that order; no inline scripts, handlers or `<style>`. |
| `quiet.js`                   | Replaces `console.log`, `info` and `debug` with no-ops before Telegram's script runs: that script logs every event it sends or receives, SecureStorage values included, and sends several while it loads. |
| `app.js`                     | Screens, reading the payload (§13.2), key storage (§13.3: a SecureStorage adapter with timeouts, restore, entry, key names and the key list, Add and Forget), display (§13.4). Its pure helpers are exported for the Node tests; the page logic runs only when `Telegram.WebApp` exists. |
| `crypto.js`                  | Pure functions: key parsing, key ID, payload decoding, unpadding and decryption (§12). Also runs under Node for tests. Exports `parseKeyHex`, `keyIdOfHex`, `importDecryptKey` (→ `{key, keyId}`), `decodePayload` (checks 1–4 of §12.5), `decryptPayload` (checks 5–8), `PayloadError` (`.code`), `ERROR_CODES` and `ERROR_MESSAGES`. Uses only `crypto.subtle`, `TextDecoder` and typed arrays; its base64url decoder is hand-written and strict. |
| `style.css`                  | Styles, following Telegram's theme colors.                                                                             |
| `vendor/telegram-web-app.js` | Verbatim pinned copy of Telegram's official script (version and SHA-256 in §1).                                        |
| `test/`                      | Never deployed. `crypto.test.js` and `app.test.js`: `node --test` suites using `testvectors/crypto-v1.json`, run as `node --test miniapp/test/*.test.js`. `app.test.js` also checks the CSP against §13.5, the script order, a forbidden-API scan and the vendored script's SHA-256 (§1). `harness.html`/`harness.js`: a local page that frames the real `index.html` with Telegram launch parameters and answers its SecureStorage requests from an in-memory store that behaves like Telegram for Android (10 items, `QUOTA_EXCEEDED`, restore), and drives the key flows: entry, names, the key list, Add and Forget (serve the repo root with `python3 -m http.server`). |
| `host/`                      | Never deployed itself. `stage.sh <out-dir>` copies exactly the deployed files below, plus `cloudflare/_headers` and `cloudflare/404.html`, into a new folder outside the repo; `verify.sh <url>` checks a published copy over HTTPS (§13.6). |

- **Deployed files:** `index.html`, `app.js`, `crypto.js`, `quiet.js`,
  `style.css` and `vendor/telegram-web-app.js`. Nothing under `test/` or
  `host/`. On Cloudflare (§13.6) the deploy folder also carries
  `_headers` (read by Cloudflare, never served) and a static `404.html`.
- No npm packages and no other third-party code. Telegram's script is
  self-hosted so that Telegram's servers never serve code into the
  page; it is updated only by replacing it with a newer official copy.
- The page uses only these parts of `Telegram.WebApp`: `ready`,
  `expand`, `isVersionAtLeast`, the theme parameters and
  `SecureStorage` (`getItem`, `setItem`, `restoreItem` and `removeItem`,
  and `clear` only for **Erase all keys**, §13.3). It never calls
  `sendData` or `openLink`, and never uses `CloudStorage` or
  `DeviceStorage`.

### 13.2 Opening a message

- Each forwarded message carries one inline `web_app` button per part
  (§3) with the URL `<miniapp_url>#m=<payload>`. Telegram keeps the hash
  and appends its own launch parameters after it with `&` (§11).
- The page reads `m` from `location.hash` only. Nothing puts a payload
  in the query string, which would send it to the host.
- Every screen has a **Key** link to the key screen (§13.3). Opened
  without `m`, the page shows the key screen.

### 13.3 Key storage (entered once)

- Keys live in `Telegram.WebApp.SecureStorage` (Bot API 9.0+), which
  Telegram keeps encrypted in the Android Keystore or the iOS Keychain.
  Each key is one item named `key_<keyId>` (8 hex digits) holding its
  64 hex digits. One more item, `names`, holds the key list (below). The
  storage's limit is 10 items, so a phone holds at most 9 keys. On
  Telegram for Android that means 9 key IDs between two erases, because
  a forgotten key keeps its place (below).
- To open a payload, the page looks up the key named by the payload's
  key ID:
  - found: decrypt;
  - missing, but `getItem` reports that it can be restored on this
    device: `restoreItem`, which asks the owner for permission;
  - missing: the entry screen, "Enter the key for ID xxxxxxxx". The
    input must be a valid key (§12.1) whose ID matches before it is
    saved with `setItem`.
  - Opening a message is this one lookup. The key list isn't read, and
    the message screen shows the key ID, not a name (§13.4).
  - "Missing" means `getItem` returned `null`, `""` or the string
    `"null"`. Telegram for Android returns `"null"` for a removed item
    and `""` for one that was never stored (§11). A real key is 64 hex
    digits, so it can't collide with these.
- So the key is entered once per phone. It is asked for again only when
  Telegram can't restore it (for example on a new phone), or for a new
  key after a change.
- **Restore.** Only when `getItem` reports `canRestore`; `restoreItem`
  has no timeout, because Telegram waits for the owner's answer. If the
  owner declines, or it fails or returns nothing, the page shows the
  entry screen. A restored value is checked like a stored one. The
  `names` item is restored the same way when the key list is read; if
  that fails, the list reads as empty. Telegram for Android has never
  reported `canRestore` (§11), so on that client a key that is gone is
  typed in again.
- **Entry.** The key is typed or pasted into a password field (§13.5).
  It must parse (§12.1) and its ID must be the payload's ("That key has
  ID yyyyyyyy; this message needs xxxxxxxx"), and only then is it stored
  as `key_<keyId>` (64 lowercase hex digits) and the message decrypted.
  The field is cleared on every submit and whenever the screen changes.
  A stored value that isn't a valid key for its ID shows "The stored key
  for ID xxxxxxxx is invalid" with **Enter key**, which overwrites it.
  The entry screen also takes an optional name for the key (below).
- Earlier keys stay stored, so older messages stay readable.
- **Key names and the key list (`docs/DECISIONS.md` D8).** `SecureStorage` can't
  list its items, so the page keeps the list itself, in one more item
  called `names`. It is in the same storage on the same phone, holds key
  IDs and names and never a key, and goes nowhere else: not to a server,
  not to Telegram's cloud, not to browser storage. A name is only a
  label on this phone. It is never in a message or a URL, and the
  forwarder knows nothing of it.
  - Value: a JSON array of `[keyId, name]` pairs in the order added,
    such as `[["11ab8789","Home phone"],["5c03e1aa","Key 1"]]`. An empty
    list is stored as `[]`; the page never removes `names`.
  - It is read strictly. Anything else counts as an empty list and is
    overwritten by the next save: text that isn't a JSON array, more
    than 9 pairs, a pair that isn't an 8-digit lowercase hex key ID and
    a valid name, a repeated ID or a repeated name. The keys of a lost
    list still work; they are just not listed.
  - A name is 1–24 characters once trimmed, with no control characters
    or line breaks, and no two keys share one. Left blank, the key is
    called **Key N**, with the lowest N not in use.
  - A name that looks like a key (16 or more hex digits once spaces and
    dashes are removed) is refused and removed from its field, so a key
    typed into the wrong field is never stored or shown as a name. The
    name is checked before the key.
  - The key screen says that keys and their names live only in
    Telegram's secure storage on this phone, and shows one row per
    listed key: its name, "ID xxxxxxxx" and **Forget…**, or "No keys
    listed yet". It reads `names` when it opens; the keys themselves are
    not read.
  - **Add**: an optional name, then any valid key. The key is stored
    under its own ID and listed: `Saved "Home phone" (ID xxxxxxxx)`.
    Adding a stored key again overwrites it: with a new name it is
    renamed, and with the name left blank it keeps its name.
  - **Forget…** on a row asks in the page (`Forget "Home phone" (ID
    xxxxxxxx)?`), with no storage call until the owner confirms. Then
    the key is removed, and its row.
  - **A key that isn't listed** (one stored before keys had names, or
    one whose list write failed) is forgotten by a typed 8-hex key ID.
    `getItem` checks that the item exists (`null`, `""` or `"null"`: "No
    key with ID xxxxxxxx is stored on this phone"), the owner confirms
    in the page, then `removeItem`. An item that isn't a valid key can
    be forgotten too.
- **Write order.** The page first checks the name and reads `names`.
  Then the key always comes before the list, so a failed second step
  never blocks decryption and never leaves a forgotten key behind:

  | Action     | Order                                             | If the second step fails |
  | ---------- | ------------------------------------------------- | ------------------------ |
  | Add, entry | `setItem` of `key_<keyId>`, then `setItem` of `names` | The key works but isn't listed: "Saved, but it couldn't be added to the list (ID xxxxxxxx)". Adding it again lists it. |
  | Forget     | `removeItem` of `key_<keyId>`, then `setItem` of `names` | The key is gone and its row stays: "Forgot the key with ID xxxxxxxx, but the list couldn't be updated. If it is still listed, forget it again." **Forget…** on the row again clears it. |

  On the entry screen the list is best effort: if `names` can't be read
  or written, the key is stored all the same, the message opens with
  that "Saved, but…" note above it, and the stored list is left as it
  was. On the key screen an unreadable `names` is a storage failure
  (below).
- `SecureStorage` holds only `key_<keyId>` items and `names`, so at most
  9 keys. The page refuses a new key while 9 are listed, before any
  write. Telegram refuses an 11th item (Telegram for Android reports
  `QUOTA_EXCEEDED`), which also counts keys that aren't listed and, on
  Telegram for Android, keys that were forgotten (next item). Either way
  the page says "This phone's key storage is full. Forgetting a key may
  not free its place: use Erase all keys on the Key screen, then add the
  keys you need again." and stays where it is; this is not a storage
  failure.
- **A forgotten key keeps its place on Telegram for Android (§11).**
  Telegram's script sends `removeItem` as a save of `null`, and that
  client stores the text `"null"` in the item instead of deleting it.
  The key itself is gone and the item reads as missing (above), but it
  still counts towards the 10 items. So on that client the storage fills
  up with every item name ever written: 9 key IDs and `names`, whether
  or not those keys were forgotten since. A forgotten key can be saved
  again, because its own item is overwritten; only a key ID that is new
  to the phone needs a free place.
- **Erase all keys (`docs/DECISIONS.md` D11).** The last action on the key
  screen empties the storage with `SecureStorage.clear`: every key, the
  list and the places of forgotten keys. It is the only way to make room
  again on Telegram for Android.
  - **Erase all keys…** asks in the page ("Erase all keys and names on
    this phone? No message can be opened here until its key is entered
    again."), with no storage call until the owner confirms. Only one
    confirmation is open at a time, and none outlives its screen.
  - After `clear` the page reads `names` back, because Telegram for
    Android answers a `clear` that failed as done. If the list is still
    there, the page says "The keys couldn't be erased: they are still
    stored on this phone" and leaves the rows as they are. Otherwise it
    shows "Erased all keys on this phone" and an empty list.
  - Nothing is restored after an erase. The keys the owner still needs
    are added again, from the password manager.
  - `clear` is called from nowhere else.
- `getItem`, `setItem`, `removeItem` and `clear` time out after 5 s.
- If `SecureStorage` is unavailable (Telegram too old, or a client
  without secure storage, such as Telegram Desktop, Web or macOS, which
  answer `secure_storage_failed`), fails or doesn't answer, the page says
  so and stops. It never
  falls back to any other storage, and never uses Telegram's cloud
  storage.
- In memory, a key is imported as a non-extractable `CryptoKey` and the
  hex text is dropped.

### 13.4 Display and errors

- The decrypted text is inserted with `textContent`, never as HTML. It
  is shown pre-wrapped and selectable, with a **Copy** button (the
  clipboard API, falling back to selecting the text and the copy
  command). Links are neither clickable nor fetched. Above the text the
  page shows "Key ID xxxxxxxx", so the owner can compare it with the
  Config screen (§4), and a split message also shows "Part i of n"
  ("Part 2 of 3 · Key ID xxxxxxxx"). The key's name isn't shown here:
  it would cost a second storage call for every message.
- The text is removed from the page as soon as another screen is shown.
- Error screens never show any decrypted text:

  | Condition                                       | Message                                                      |
  | ----------------------------------------------- | ------------------------------------------------------------ |
  | No stored key for the payload's key ID          | "No key for ID xxxxxxxx on this phone", above the entry field "Enter the key for ID xxxxxxxx" |
  | Decryption fails, or bad padding / part numbers | "Can't decrypt: this message is damaged or was altered"      |
  | Unknown version                                 | "Made by a newer SMS Forwarder: update the Mini App"         |
  | `m` missing or not base64url                    | "This message link is incomplete"                            |
  | Telegram older than Bot API 9.0                 | "Update Telegram to read encrypted SMSs"                     |
  | A key is stored for the ID but isn't a valid key for it | "The stored key for ID xxxxxxxx is invalid", with **Enter key** |
  | `SecureStorage` fails or is unsupported         | "This Telegram app can't store keys securely. Open the message in Telegram for Android or iOS." |
  | `SecureStorage` doesn't answer within 5 s       | "Telegram didn't answer: open this from the Read button in Telegram" |
  | Saving a new key while 9 are listed, or while the storage is full (`QUOTA_EXCEEDED`) | "This phone's key storage is full. Forgetting a key may not free its place: use Erase all keys on the Key screen, then add the keys you need again." (the owner stays on the entry or key screen) |
  | **Erase all keys** was answered, but the list is still stored | "The keys couldn't be erased: they are still stored on this phone" (the rows stay) |
  | A name over 24 characters, or with a control character | "Enter a name of up to 24 characters, or leave it blank" (nothing is stored) |
  | A name that looks like a key                    | "That name looks like a key. Type the key in the Key field and a short name here." (the name field is cleared; nothing is stored) |
  | A name another key has                          | `Another key is already called "Home phone"` (nothing is stored) |
  | The key was stored but the list couldn't be written | "Saved, but it couldn't be added to the list (ID xxxxxxxx)" (on the key screen, or above the opened message) |
  | A key was forgotten but the list couldn't be read or written | "Forgot the key with ID xxxxxxxx, but the list couldn't be updated. If it is still listed, forget it again." |
  | A typed key whose ID isn't the payload's        | "That key has ID yyyyyyyy; this message needs xxxxxxxx" (on the entry screen; nothing is stored) |
  | A typed key that doesn't parse (§12.1)          | "Enter the key as 64 hex digits (0–9, a–f). Spaces and dashes are ignored." (the Config screen's text) |
  | Anything unexpected (no decrypted text involved) | "Something went wrong: this message can't be opened here"   |

### 13.5 Security rules

- Content Security Policy, as a `<meta>` tag in `index.html`:

  ```
  default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline';
  img-src 'self' data:; connect-src 'none'; base-uri 'none'; form-action 'none'
  ```

  The page makes no network requests after it has loaded.
- The key input is `type="password"` with `autocomplete="off"`,
  `autocapitalize="off"` and `spellcheck="false"`. The name inputs are
  plain text (`autocomplete="off"`, `maxlength="24"`): a name is not a
  secret, and one that looks like a key is refused (§13.3).
- Parsing is strict: base64url characters only, and length and header
  checks before any decryption.
- Nothing is stored except the keys and their names: no plaintext, no
  history, no logs, no analytics. Telegram's script copies the launch parameters, which
  include the ciphertext, into `sessionStorage`; that is ciphertext only.

### 13.6 Hosting and compatibility

- Any static HTTPS host that serves the six deployed files of §13.1
  unchanged, such as GitHub Pages, Cloudflare Pages or the owner's own
  server. No server-side code. Never publish the `miniapp/` folder
  itself: it also holds `test/` and `host/`.
- **Chosen host: a Cloudflare Worker with static assets, at
  `https://<worker>.<account-subdomain>.workers.dev/`.** Only
  `miniapp/host/stage.sh` builds the folder (the six
  deployed files of §13.1 plus `host/cloudflare/_headers` and
  `404.html`). The owner uploads it to the same Worker in the Cloudflare
  dashboard (or with `npx wrangler deploy --assets <folder> --name
  <worker>`, run outside the repo). Then `miniapp/host/verify.sh <url>`
  must print `ALL PASS`:
  - every deployed file returns 200 with its repo SHA-256 (the vendored
    script also equals §1), `text/html` for the page and a JavaScript
    MIME type for the scripts (Cloudflare serves
    `application/x-javascript`, which browsers accept for modules);
  - `_headers` (read by Cloudflare, never served) adds
    `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`,
    `Cache-Control: no-cache` (so updates reach phones) and the §13.5 CSP
    as a header. Never `frame-ancestors`: Telegram Web frames Mini Apps;
  - repo and tooling paths (`test/`, `package.json`, `testvectors/`,
    `_headers`, `host/`) return 404 with the static `404.html`. Keep that
    file: if the Worker ever falls back to single-page-app handling, it
    would otherwise serve the page with 200 for every unknown path;
  - `/index.html` redirects only to `/` on the same host (Cloudflare
    drops `index.html`), which is why the URL ends in `/`.
- The `workers.dev` name sits under the account's own subdomain, so only
  that account can create it. Never rename or delete the Worker and
  never change the account's `workers.dev` subdomain: either changes the
  URL, which needs a visit to the forwarder phone. Keep the Cloudflare
  account under two-factor authentication. Whoever controls it can serve
  a page that reads the stored keys (§10).
- The hostname must stay the owner's for good: ideally a domain they
  own, with auto-renew and a registrar lock. Whoever later controls that
  hostname can serve a page that reads the stored keys, because
  `SecureStorage` is shared by every page the bot opens. A free
  subdomain such as `<user>.github.io` is only as safe as that account:
  if the account is ever deleted, someone else could claim the name.
- The URL is entered once in the Config Activity as `miniapp_url` (§8).
  It must:
  - start with lowercase `https://`, followed by a non-empty host (an
    optional `userinfo@` and `:port` are allowed, and `[IPv6]` too) and a
    path of at least `/`;
  - use only the RFC 3986 characters `A–Z a–z 0–9 - . _ ~ : / ? [ ] @ ! $
    & ' ( ) * + , ; = %`, with `%` only as `%` plus two hex digits;
  - contain no `#`, and be at most 512 characters long.

  Why: the button URL is budgeted to the character (§12.4). Without a
  path, Telegram adds a `/`; any other character may be percent-encoded
  on the way. Either would push a full part over the URL limit. The
  `#` would collide with the `#m=` fragment (§13.2). Changing
  it needs a visit to the forwarder phone. To move hosts, keep the old
  URL and redirect it with HTTP 301; browsers carry the `#m=` fragment
  across redirects. Updating the page's own code needs no phone changes.
- No @BotFather setup is needed for inline `web_app` buttons. Don't set
  a menu button: the **Key** link covers it, and someone with the token
  could quietly repoint it (§10).
- Supported clients: Telegram for Android and iOS with Bot API 9.0+
  (for `SecureStorage`).

---

## 14. Messages Read from Notifications

Some messages never reach an app as an SMS, so the receiver of §6 never
sees them:

- **RCS chats** travel over the internet inside the messaging app and
  raise no `SMS_RECEIVED`.
- **Code SMS that Android withholds.** For three hours, Android 17 holds
  back `SMS_RECEIVED` and filters the SMS provider for an SMS in the
  WebOTP format (a last line `@domain #code`) or the SMS Retriever
  format (a code with an app hash), for every app that isn't the
  intended recipient. For an app that targets API 37 or higher it does
  the same for any SMS that holds a one-time code, so this app stays at
  `targetSdk` 34 (`docs/DECISIONS.md` D14).

The messaging app still shows both at once, in a notification. So the
forwarder has a second, optional trigger: it reads message notifications
(`docs/DECISIONS.md` D13). §11 has what was measured.

### 14.1 Sources

Exactly two apps are read:

| Source     | Package                                                                  | Covers                                               |
| ---------- | ------------------------------------------------------------------------ | ---------------------------------------------------- |
| `MESSAGES` | The phone's default messaging app (`Telephony.Sms.getDefaultSmsPackage`) | RCS chats, withheld code SMS, and MMS text it shows. |
| `WHATSAPP` | `com.whatsapp` and `com.whatsapp.w4b`                                    | WhatsApp and WhatsApp Business messages.             |

- The package name decides first. A notification of any other app is
  dropped before anything in it is read.
- There is no stored setting. Android binds the listener only while the
  owner has granted the app **notification access**, and that is the
  feature's only switch: with access both sources are read, without it
  neither.
- The manifest declares a `<queries>` entry for `smsto:` links. Without
  it, package visibility hides the messaging app and the default-app
  lookup returns null. A query on `SMS_DELIVER` doesn't work, because
  Android ignores protected broadcasts in queries.

### 14.2 What is read

The trigger is `notify/MessageNotificationListener`, a
`NotificationListenerService`. It is driven by Android's callbacks only:
it doesn't poll, runs no foreground service and does no work between
messages. Its manifest entry asks Android never to deliver ongoing
notifications to it.

For a notification of a source, `notify/NotificationIntake` decides
which messages are new:

- A `MessagingStyle` notification lists the conversation's unread
  messages, each with a sender, a text and a time. Each incoming one
  becomes an in-memory message `{ from, body, timestamp, source }`.
- Never forwarded: the phone user's own replies in that list, empty
  texts, group summaries, ongoing notifications, and a notification
  that is neither a `MessagingStyle` nor of category `msg` (a call, a
  backup).
- A notification is posted again with every new message and still lists
  the earlier ones. Per conversation the intake remembers the time of
  the newest message it has handled and gives only later ones. It keeps
  no text.
- When the listener connects (at start, after a restart, when access is
  granted), what is already showing is marked as handled and **not**
  forwarded, and a message older than that moment counts as history.
- A message notification without a `MessagingStyle` gives its title as
  the sender and its text, once per text.

Like the receiver, the listener persists nothing and logs nothing (§8).
An unreadable notification is skipped.

### 14.3 Sender, rules and format

- `from` is the sender **as the notification shows it**: the contact's
  name for a saved contact, otherwise the number or the sender ID.
- All rules apply to every source; a rule can't be limited to one
  source. `senderName` compares the shown sender directly (§5.3).
  `fromNumber` matches when the shown sender is that number or sender
  ID, so it doesn't match a saved contact.
- The plaintext's first line names the source (§12.3): `SMS from`,
  `Message from` for `MESSAGES`, `WhatsApp from` for `WHATSAPP`. The
  visible Telegram text stays "🔒 Encrypted SMS" (§3), and the Mini App
  needs no change: it shows the plaintext as it is.
- The text is what the notification holds. Android caps a notification's
  text at about 1,024 characters.

### 14.4 One message, forwarded once

An ordinary SMS reaches the app twice: as `SMS_RECEIVED`, and seconds
later as the messaging app's notification. `notify/RecentMessages`
keeps the two from both being forwarded:

1. The SMS path notes each SMS it sees, forwarded or not.
2. A `MESSAGES` message first waits `NOTIFICATION_GRACE_MS` (5 s). If
   the SMS path saw the same text in the last 10 minutes, the message is
   dropped: the SMS path has the number and the whole text, so it goes
   first.
3. Otherwise the message goes through §6 from step 2. When a rule
   matches, its text is claimed before the send.
4. An SMS whose text was claimed in the last 4 hours is dropped. This is
   the withheld code SMS that Android hands over three hours later.

- Each mark is used up by one match, so two equal messages in a row are
  both forwarded.
- A mark is the SHA-256 of the first 128 code points of the text, with
  whitespace runs collapsed, because a notification may cut a long text
  and lay out its line breaks differently. Marks are in memory only,
  expire, and are bounded (64 per list). No text is kept.
- `WHATSAPP` messages don't wait and are never matched against an SMS.
- Accepted:
  - if the app's process was restarted in between, a withheld SMS can be
    forwarded a second time three hours later;
  - if a `MESSAGES` message matched no rule, the late SMS is still
    evaluated on its own, since its number may match where the name
    didn't;
  - an SMS and a message read from a notification that share their
    first 128 characters count as one message.

### 14.5 Setup

Optional. On the **Setup** screen's card "Messages that aren't SMS", or
over adb (`SETUP.md`):

1. **Notification access** for the app: the card's **Open** button
   leads to Android's setting, or
   `adb shell cmd notification allow_listener dev.smsforwarder/dev.smsforwarder.notify.MessageNotificationListener`.
2. **One-time codes**, on Android 15 and later. Android hides a
   notification that holds a one-time code from a listener: the app gets
   a placeholder with no sender and no text, which no ordinary rule
   matches. Allowing an app-op lifts that:
   `adb shell cmd appops set --user 0 dev.smsforwarder RECEIVE_SENSITIVE_NOTIFICATIONS allow`.
   Only adb can do it. It takes effect when the listener is next bound:
   turn notification access off and on, or restart the phone.

The card shows whether access is granted and, on Android 15 and later,
whether codes are readable. Neither counts for the landing screen (§2).

### 14.6 Limits

- Nothing to read, so nothing forwarded: a muted chat; a chat that is
  open on the screen; the messaging app's or WhatsApp's notifications
  switched off; WhatsApp with notification previews off.
- The first unlock after a restart is needed here too (§9 item 4):
  Android doesn't bind the listener before it.
- None of this is a documented contract of either app or of the app-op.
  An update of the messaging app, of WhatsApp or of Android can change
  it, and on an unattended phone that shows only as messages that stop
  arriving. The SMS path of §6 doesn't depend on any of it.
- The rules run over the phone user's private chats in both apps. That
  person must have agreed to it (`README.md`, "Responsible use").
- MMS isn't handled as such. An MMS's text is forwarded only when the
  messaging app shows it in a notification.
