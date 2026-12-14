# Design decisions

The decisions behind SMS Forwarder that [`Specification.md`](../Specification.md)
builds on, with the reason for each. Code comments cite them as
"docs/DECISIONS.md D8". The numbers are permanent, so a replaced decision
keeps its number and says what replaced it.

The first part lists the numbered decisions. The second lists the smaller
defaults that the code and the tests rely on.

## Decisions

### D1 — Not a design decision

D1 recorded a working arrangement from the first development phase. The
number is kept so the others don't move.

### D2 — Release build

A phone that is left alone gets a signed, non-debuggable release APK.

- The keystore and its passwords stay outside the repository. Whoever builds
  the release sets four Gradle properties in their own
  `~/.gradle/gradle.properties` ([`SETUP.md`](../SETUP.md), section 4).
- With none of the four set, every other task works and the release APK is
  built unsigned. With only some set, the build stops and names the missing
  property, never a value.
- No code shrinking (R8). `kotlinx.serialization` would need keep rules, and
  a mistake there would only show on the phone. The app is sideloaded, so its
  size matters little. It uses only the core Material icon set, which keeps
  the APK small without shrinking.

### D3 — Match all or any

Each rule has `match: "all" | "any"` over its enabled conditions.

- It is stored as the JSON field `match`, which defaults to `"all"`, so rules
  stored by an earlier build still decode.
- Rules stay OR'd together: an SMS is forwarded if any enabled rule matches.

### D4 — Empty rules

A rule with no enabled conditions never matches, whether it is `all` or
`any`. Otherwise switching off a rule's last condition would turn it into
"forward everything".

### D5 — No key list in the Mini App (replaced by D8)

Telegram's `SecureStorage` can't list its items, so the first key screen
offered only **Add** and **Forget** by a typed key ID. D8 replaced this.

### D6 — Measure the platform first

The assumptions about Telegram's clients were measured with a test bot and a
real phone before the encryption and the Mini App were built: the longest
button URL, what happens to the `#m=` fragment, and how `SecureStorage`
behaves. Specification §11 records the results.

### D7 — Keyboard for `fromNumber`

The rule editor's number field opens the phone keypad, with an **ABC/123**
toggle to the text keyboard. Specification §5.3 also accepts alphanumeric
sender IDs such as `MyBank`, which a keypad can't type.

### D8 — Key names and a key list in the Mini App

Replaces D5.

- `SecureStorage` still can't list its items, so the page keeps the list
  itself in one extra item, `names`: a JSON array of `[keyId, name]` pairs.
  It holds key IDs and names, never a key.
- Telegram allows 10 items, so a phone holds 9 keys at most, plus `names`.
- Names live only on the phone that reads the messages. They are labels: the
  key ID stays in the message format, and it is how the Mini App finds the
  right key and catches a mistyped one.
- The Key screen lists the keys by name, with **Forget…** on each row.
  Forget by a typed key ID stays as a fallback for a key that isn't listed.
- A key is written before the list and removed before it, so a failed second
  step never blocks a message or keeps a forgotten key.
- A name that looks like a key (16 or more hex digits) is refused. There is
  no Rename on the row: adding the key again with a new name renames it.

### D9 — Two screens on the forwarder

The single Activity has two screens, **Setup** and **Rules**, as tabs of a
bottom bar.

- The status card with **Forward SMS** is on both.
- A launch opens on Rules when setup is complete (token, chat, Mini App URL
  and key valid, SMS permission granted, battery unrestricted, "pause app if
  unused" off), otherwise on Setup.
- The forwarder holds one key, with no name and no key screen. **Remove key**
  (confirmed) deletes it and turns **Forward SMS** off in one write. A new key
  is then saved, and the switch is turned on again by hand, so a new key never
  restarts forwarding by itself.

### D10 — App icon

The launcher icon is made from `icon.jpeg` by `tools/make-icon.py`.

- The picture is scaled until the arrows, the plane and the text sit inside
  the adaptive icon's 66 dp safe circle, so no launcher mask cuts them.
- Everything outside the dark square is filled with the square's own edge
  colours.
- There is no themed (monochrome) icon: it needs a vector drawing.

### D11 — Erase all keys in the Mini App

Changes D8's storage rules for one action.

- Telegram for Android doesn't delete a removed `SecureStorage` item. It
  stores the text `"null"` in it, so a forgotten key keeps its place, and the
  10 items fill up with every item name ever written for that bot on that
  phone (Specification §11 has the measurements).
- The Key screen has **Erase all keys…**, behind a confirmation in the page.
  It calls `SecureStorage.clear`, the only call that frees those places, then
  reads `names` back to check that the erase happened.
- `clear` is called from that one action and nowhere else.
- Not chosen: explaining the limit in texts only (no way out when the storage
  is full), and reusing fixed slots with an index in `names` (a second storage
  read for every message and a new storage layout).

### D12 — The forwarder phone keeps its screen lock

- The forwarder doesn't have to be a spare phone. It can be a phone in
  everyday use by someone who never operates the app, with their agreement
  ([`README.md`](../README.md), "Responsible use").
- So the phone's screen lock stays. After a restart Android delivers no SMS to
  apps until the phone has been unlocked once, and forwarding resumes then.
  That is accepted for a phone that is unlocked every day.
- "Unattended" means that nobody operates or maintains the app, not that
  nobody touches the phone.
- Untested: whether an SMS that arrives between the restart and the first
  unlock is forwarded after the unlock or not at all.

### D13 — Messages read from notifications

The forwarder can also read the message notifications of the phone's default
messaging app and of WhatsApp (Specification §14).

- **Why.** Two kinds of message never reach an app as an SMS:
  - RCS chats, which travel over the internet inside the messaging app;
  - on Android 17, code SMS in an auto-fill format, which the system
    withholds from other apps for three hours (D14).

  The messaging app still shows both at once, in a notification.
- **How it fits "no long-running service".** Android offers one way to be
  told about another app's notifications: a `NotificationListenerService`,
  which Android binds itself while the owner has granted notification access.
  The reader only answers its callbacks. It doesn't poll, runs no foreground
  service and does no work of its own between messages. It is the one
  exception to that rule.
- **Two sources, nothing else.** Every other app's notification is dropped on
  its package name, before anything in it is read.
- **WhatsApp is always included** (owner, 2026-12-14). Notification access is
  the feature's only switch, so there is no stored setting for it.
- **One-time codes need a setting only adb can make.** Android 15 and later
  hide a notification that holds a one-time code from listeners, unless the
  app-op `RECEIVE_SENSITIVE_NOTIFICATIONS` is allowed. It takes effect when
  the listener is next bound.
- **Accepted limits.** The sender is what the notification shows: a name for
  a saved contact, otherwise the number. A muted chat, a chat that is open,
  and WhatsApp with previews off give nothing to read. None of this is a
  documented contract of either app, so an update can change it.
- **Consent.** The rules now also run over the phone user's private chats.
  That person must agree to it, not only to SMS forwarding
  ([`README.md`](../README.md), "Responsible use").

### D14 — The app keeps targeting API 34

- Android 17 withholds `SMS_RECEIVED` for three hours for a code SMS in the
  WebOTP or SMS Retriever format, for every app that isn't its intended
  recipient.
- For an app that targets API 37 or higher, it does the same for any SMS that
  holds a one-time code.
- So `targetSdk` stays below 37, whatever else is upgraded. Raising it would
  end the forwarder's main use. The codes Android withholds anyway are what
  D13's notification reader is for.

## Defaults

Smaller choices made while the specification was written. Each is also in the
section of `Specification.md` it belongs to.

### Rules

- **`timeWindow`**
  - It works to the minute: 17:00:59 is inside `[…, 17:00]`.
  - `start == end` is a one-minute window.
  - A window that wraps midnight (`end < start`) belongs to the day it starts
    on. Fri 22:00–02:00 with days = {Fri} matches Sat 01:00 but not Fri 01:00.
  - An empty set of days never matches.
  - Days outside 1..7 and minutes outside 0..1439 are invalid.
- **`fromNumber`**
  - Both sides are stripped of `+`, whitespace, `-`, `(` and `)`, then compared
    ignoring case, so alphanumeric sender IDs such as `MyBank` work.
  - An empty normalized value never matches.
  - National and +E.164 forms are not treated as equal, so the UI says to
    enter the number as the SMS shows it.
- **`containsKeyword` and `regex`**: an empty or blank keyword or pattern
  never matches.
- **Rule engine result**: `RuleEngine.evaluate` returns a Boolean.

### Key and plaintext

- **Key input** (Specification §12.1)
  - ASCII whitespace (space, tab, CR, LF) and `-` are ignored.
  - Only ASCII `0-9a-fA-F` is accepted: no NBSP, no fullwidth digits.
  - The key is stored as 64 lowercase hex digits.
- **Plaintext timestamp**: device-local `uuuu-MM-dd'T'HH:mm:ss`.

### Mini App URL

Specification §13.6.

- It starts with `https://` and has a non-empty host and a path (at least
  `/`).
- It uses only RFC 3986 characters:
  `A–Z a–z 0–9 - . _ ~ : / ? [ ] @ ! $ & ' ( ) * + , ; = %`.
- It has no `#` and is at most 512 characters long.
- Why the path matters: without one, Telegram may add a `/`, which pushes a
  full part over the URL limit.
- Why the character limit matters: other characters may be percent-encoded,
  which also makes the URL longer.
- **URL budget**: `MAX_PARTS × MAX_BUTTON_URL_LENGTH ≤ 9000`, so the button
  URL limit is at most 3000.

### Payload errors

Both implementations and the test vectors use the same error codes, checked in
this order:

1. `badBase64`: the payload contains characters outside `[A-Za-z0-9_-]`, its
   length ≡ 1 (mod 4), or its trailing bits aren't canonical.
2. `unknownVersion`: the first byte isn't `0x01`.
3. `tooShort`: the payload is under 36 bytes.
4. `badPart`: `part` and `parts` fail `1 ≤ part ≤ parts ≤ 3`.
5. `keyMismatch`: the payload's key ID doesn't match the key.
6. `authFailed`: GCM authentication fails.
7. `badPadding`: the padding is wrong.
8. `badUtf8`: the plaintext isn't valid UTF-8.

The Mini App turns them into these messages (Specification §13.4):

| Codes                                            | Message                                                 |
| ------------------------------------------------ | ------------------------------------------------------- |
| `badBase64`, `tooShort`, or `m` missing          | "This message link is incomplete"                       |
| `unknownVersion`                                 | "Made by a newer SMS Forwarder: update the Mini App"    |
| `badPart`, `authFailed`, `badPadding`, `badUtf8` | "Can't decrypt: this message is damaged or was altered" |
| `keyMismatch`                                    | "No key for ID xxxxxxxx on this phone"                  |

### Failures and logging

- **Failure notice** (Specification §7): if the final result of an encrypted
  send (an SMS or the setup test) is a 400, the app sends exactly one failure
  notice and never retries it. A missing key or Mini App URL means the SMS is
  simply dropped (§6 step 2), with no notice.
- **No per-SMS logs**: the receiver logs nothing per SMS: no outcome, no rule
  and no exception text. The in-memory `DeliveryStatus` is the only record. The notification listener (D13) follows the same rule.

### Notifications

Specification §14.

- **Wait before a notification message is forwarded**: 5 s
  (`NOTIFICATION_GRACE_MS`), only for the messaging app's notifications, so
  the SMS path can go first.
- **Marks**: an SMS is remembered for 10 minutes, a claim from a notification
  for 4 hours; 64 of each at most; a mark is the SHA-256 of the first 128
  code points of the text with whitespace runs collapsed.
- **Conversations remembered**: 256.
- **On connecting**, what is already showing is marked as handled and not
  forwarded.
