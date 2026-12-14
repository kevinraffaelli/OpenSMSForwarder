# SMS Forwarder

[![CI](https://github.com/kevinraffaelli/OpenSMSForwarder/actions/workflows/ci.yml/badge.svg)](https://github.com/kevinraffaelli/OpenSMSForwarder/actions/workflows/ci.yml)

SMS Forwarder is an Android app that forwards incoming SMS messages to
your Telegram. It is made for a phone that is left somewhere on its own:
you set it up once, and it keeps forwarding with nothing to re-link or
renew.

If you turn it on, the app also forwards messages that don't arrive as
SMS: RCS chats and WhatsApp messages, read from their notifications.

Every message is encrypted on the phone with AES-256-GCM before it is
sent, so Telegram only carries ciphertext. To read a message you tap a
button in the chat. That opens a small Telegram Mini App, which decrypts
the message on your own phone.

<p>
  <img src="docs/images/setup.png" width="250" alt="The app's Setup screen on a new install">
  <img src="docs/images/rules.png" width="250" alt="The app's Rules screen with two rules">
  <img src="docs/images/miniapp.png" width="250" alt="A decrypted message in the Mini App">
</p>

The app's Setup and Rules screens, and a message opened in the Mini App
(test data).

## How it works

1. An SMS arrives on the forwarder phone. Android starts the app for it:
   nothing polls, and the app runs no service of its own. With the
   optional notification reader, Android also calls the app when the
   phone's messaging app or WhatsApp shows a new message.
2. The app checks your rules. If no rule matches, nothing happens.
3. If a rule matches, the app encrypts the sender, the time and the text
   with your key.
4. It sends one message to your private chat with your Telegram bot: the
   fixed text "🔒 Encrypted SMS" and a **Read** button. The ciphertext
   travels inside the button's link. A long SMS gets up to three buttons,
   **Part 1** to **Part 3**, and a very long one is cut after the third.
5. You tap the button. The Mini App opens inside Telegram, decrypts the
   message with the key stored on your phone and shows it.

The project has two parts:

| Part | Runs on | Folder |
| ---- | ------- | ------ |
| Android app (Kotlin, Jetpack Compose) | The forwarder phone | [`app/`](app/) |
| Mini App (static HTML and JavaScript, no build step, no server code) | Telegram, on the phone you read on | [`miniapp/`](miniapp/) |

## Features

- **Rules** decide what is forwarded: a keyword, a sender, a regular
  expression, a contact name, a time window, or every SMS.
- **Messages that aren't SMS, if you want them.** With notification
  access, the app also reads the message notifications of the phone's
  messaging app and of WhatsApp, and applies the same rules. That covers
  RCS chats, and the code SMS that Android 17 holds back from apps for
  three hours. It reads no other app's notifications.
- **End-to-end encryption.** You generate the key yourself. It never
  passes through Telegram, and neither app shows it again once it is
  saved.
- **Nothing is sent unencrypted.** Without a valid key the app forwards
  nothing.
- **No history.** The app stores only your rules and settings: no SMS,
  no log and no queue. A message that can't be sent after one quick
  retry is dropped.
- **Made to run unattended.** A bot token doesn't expire, so there is no
  session to keep alive. The app's Setup screen checks the Android
  settings that keep it receiving SMS for months.
- **A small Mini App.** It makes no network requests and has no
  third-party code except a pinned copy of Telegram's own script.

## Status

Version 1.1.0 ([`CHANGELOG.md`](CHANGELOG.md)). The whole SMS path has
been tested on a Pixel 8a emulator, with the messages read in Telegram
for Android, and a trial install of 1.0.0 on a real phone passed on
2026-11-16. The notification reader, new in 1.1.0, has been tested on
the emulator with the messaging app, and on 2026-12-14 on a real Pixel
8a with RCS and WhatsApp messages. What isn't proven yet is months of
unattended running on a real forwarder phone. See [Known limitations](#known-limitations).

## What you need

- **A forwarder phone** with Android 12 or newer and a SIM. The app is
  built for the Google Pixel 8a.
- **A phone to read on**, with an up-to-date Telegram for Android or
  iOS (tested on Android). Telegram Web has no secure storage for the
  key, so it can't open messages.
- **A place to host the Mini App**: any static HTTPS host. The repo has
  scripts for a Cloudflare Worker.
- **A computer to build on**, with JDK 21, the Android SDK
  (`platform-tools`, `platforms;android-34`, `build-tools;34.0.0`) and a
  USB data cable. Node.js 20 or newer is needed only for the Mini App's
  tests.

## Setup

You do this once. Steps 1 to 4 can be done anywhere. Steps 5 to 8 need
the forwarder phone in your hands.

[`SETUP.md`](SETUP.md) is the full runbook for the same steps. It adds
the signed release build, the acceptance checks and what to do
afterwards.

### 1. Build the app

```sh
git clone https://github.com/kevinraffaelli/OpenSMSForwarder.git
cd OpenSMSForwarder
./gradlew :app:assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Gradle runs on
an installed JDK 21, whatever your default `java` is, but doesn't
download one. It finds the Android SDK through `ANDROID_HOME`, or through
`sdk.dir` in `local.properties`.

A debug build is fine for trying the app. For a phone you will leave
alone, build a signed release instead
([`SETUP.md`](SETUP.md), section 4), and decide before you install:
Android won't install a build over one signed with a different key, and
uninstalling erases the setup.

### 2. Publish the Mini App

Host your own copy, at an address you will keep:

- Whoever controls that address can serve a page that reads your keys,
  so don't use someone else's copy.
- The forwarder phone stores the address. Changing it later means going
  back to that phone.

Make the folder to upload, somewhere outside the repo:

```sh
miniapp/host/stage.sh ~/smsforwarder-miniapp
```

Upload that folder as a Cloudflare Worker with static assets, either in
the Cloudflare dashboard or with Wrangler, run from outside the repo:

```sh
npx wrangler deploy --assets ~/smsforwarder-miniapp --name <worker> --compatibility-date 2026-11-16
```

Then check what is published. The last line must be `ALL PASS`:

```sh
miniapp/host/verify.sh https://<worker>.<subdomain>.workers.dev/
```

Another static host works too, as long as it serves these six files
unchanged over HTTPS: `index.html`, `app.js`, `crypto.js`, `quiet.js`,
`style.css` and `vendor/telegram-web-app.js`. Never publish the
`miniapp/` folder itself: it also holds tests and tools. The two scripts
above are written for Cloudflare.

### 3. Create the bot

In Telegram, open a chat with @BotFather, send `/newbot` and keep the
token it gives you. Don't set a menu button or a Main Mini App for the
bot.

Turn on two-step verification for your Telegram account: whoever takes
over the account can get the token from @BotFather.

### 4. Generate the key

```sh
openssl rand -hex 32
```

Save the 64 hex digits in a password manager. You type them once on each
phone. Never send the key through Telegram.

### 5. Install the app

Turn on USB debugging on the forwarder phone and connect it. `adb` is in
the Android SDK's `platform-tools` folder.

```sh
adb install app/build/outputs/apk/debug/app-debug.apk
```

Install with `adb`, not from a browser or a file manager: Play Protect
blocks installs from those sources for apps that ask to receive SMS.

Then open the app once. A newly installed app receives no SMS until it
has been opened.

### 6. Connect Telegram and enter the key

On the app's **Setup** screen:

1. Paste the bot token and tap **Save & check token**. The app shows the
   bot's name.
2. From your own Telegram account, send `/start` to the bot. Then tap
   **Detect chat** and check that the name shown is yours.
3. Enter the Mini App URL from step 2. It starts with `https://` and
   ends with `/`.
4. Enter the key.
5. Tap **Send test message**. On your own phone, open **Part 1**: the
   Mini App asks for the key, this once. The key ID it shows must be the
   same as on the forwarder phone. Open **Part 3** too, which checks
   that the longest message arrives whole.

### 7. Prepare the phone to run unattended

The Setup screen shows the state of the first three:

- The SMS permission is granted. If Android refuses it, open **App info
  → ⋮ → Allow restricted settings**, then grant it.
- Battery is set to **Unrestricted**.
- **Pause app activity if unused** is off. Otherwise Android hibernates
  the app after a few months and takes the SMS permission away.
- The screen lock can stay on when the phone is in everyday use. After
  a reboot, Android delivers no SMS to apps until the phone is unlocked
  once, so nothing is forwarded until then. Avoid a SIM PIN: it blocks
  the SIM until it is entered.
- Never force-stop the app: it then gets no SMS until it is opened
  again.

**Optional: messages that aren't SMS.** To also forward RCS chats, the
code SMS Android 17 holds back, and WhatsApp messages, give the app
notification access and let it see one-time codes. Both can be done over
adb while the phone is connected:

```sh
adb shell cmd notification allow_listener dev.smsforwarder/dev.smsforwarder.notify.MessageNotificationListener
adb shell cmd appops set --user 0 dev.smsforwarder RECEIVE_SENSITIVE_NOTIFICATIONS allow
```

Then restart the phone and unlock it, so the second setting takes
effect. Android 15 and later hide one-time codes from notification
readers without it, and only adb can change it. The Setup screen's card
"Messages that aren't SMS" shows the state of both, and its **Open**
button leads to the first setting. Read [Responsible use](#responsible-use)
first: the rules then also run over the phone user's private chats.

### 8. Add rules and switch on

On the **Rules** screen, tap **Add rule** and add at least one rule.
Then turn **Forward SMS** on, and send the phone an SMS that matches to
check. Send it as a plain SMS: between two phones that both use RCS
chats, a test message travels as RCS, which only the notification reader
sees. Turn USB debugging off when you are done.

## Using it

- **Reading.** Each forwarded SMS arrives as "🔒 Encrypted SMS" in your
  chat with the bot. Tap **Read**, or a **Part** button, to open it.
  The first line says where the message was read: "SMS from", "Message
  from" (the messaging app's notification) or "WhatsApp from".
- **Keys on your phone.** The **Key** button at the bottom of the Mini
  App opens the key screen, where you add a key with a name, forget one,
  or erase them all. A phone holds 9 keys. On Telegram for Android a
  forgotten key keeps its place, so when the storage is full, use
  **Erase all keys** and add the keys you need again.
- **A new phone or a reinstalled Telegram** needs the key typed in
  again.
- **Changing the key** needs the forwarder phone: **Remove key**, which
  also turns forwarding off, then save the new key, enter it in the Mini
  App, send a test message and turn **Forward SMS** on again. The Mini
  App keeps the old key, so earlier messages stay readable.
- **Updating the Mini App** needs no visit: run `stage.sh` again, upload
  the folder to the same Worker, then run `verify.sh`.

Forwarding stops when the switch is off, the token is revoked, the bot
is blocked, the key or the Mini App URL is removed, the phone is off or
has no network, the app was force-stopped, or the phone rebooted and
hasn't been unlocked yet. An SMS that can't be sent is dropped, never
sent later. If Telegram rejects an encrypted message, the bot sends a
short notice that an SMS couldn't be delivered, without any of its
content.

## Rules

A rule has one or more conditions. You choose per rule whether **all**
of them must match or **any** one is enough. An SMS is forwarded when at
least one rule matches. Each rule and each condition has its own switch.
The rules apply to every message the app reads, whatever its source: a
rule can't be limited to SMS or to WhatsApp.

| Condition | Matches when |
| --------- | ------------ |
| Contains keyword | The text contains the word or phrase. Case doesn't matter. |
| From number | The sender is that number or sender ID, written as the SMS shows it (`+27…` and `0…` are different). A message read from a notification shows a saved contact by name, so this doesn't match it. |
| Regex | The regular expression matches somewhere in the text. |
| Sender name | The sender is in the phone's contacts under that name. Needs the contacts permission. For a message read from a notification: the name the notification shows. |
| Time window | The SMS arrives between two times on the chosen weekdays. |
| Every SMS | Always. |

## Security

Telegram, and anyone who can read the chat, sees that a message arrived
and when, its length rounded up to the next 256 bytes, how many parts it
has, and the 8-digit ID of the key. They never see the sender or the
text.

The encryption can't protect against:

- a compromised phone or Telegram app on the reading side;
- whoever controls the address the Mini App is served from;
- whoever holds the bot token. They can post a fake **Read** button
  whose page reads the key, so treat the token like the key.

On the forwarder phone, the token and the key sit in the app's private
storage, outside Android's backups, and the app never shows them again.

[`Specification.md`](Specification.md) has the details: section 10 for
the trust model, 12 for the encryption and 13 for the Mini App.

## Known limitations

- **English only.** The texts of the app and the Mini App are in the
  code, not in translation files.
- **Few devices tested.** The app is built for the Pixel 8a and was
  tested on emulators (Android 17) and one real phone. Other phones may
  have battery settings of their own that the Setup screen doesn't check.
- **Telegram for iOS is untested.** Telegram Web can't open messages at
  all, because it has no secure storage for the key.
- **Not every message is an SMS.** An RCS chat never reaches an app as
  an SMS, and Android 17 holds back SMS written in an auto-fill format
  (a code with an app hash, or a last line like `@bank.com #123456`)
  from other apps for three hours. Without the notification reader,
  those are not forwarded, or arrive three hours late. MMS is not
  handled.
- **The notification reader depends on things that can change.** It
  reads what the messaging app and WhatsApp put in their notifications,
  and seeing one-time codes needs an Android setting that only adb can
  make. None of that is a documented contract, so an update can break
  it, and on an unattended phone that only shows as messages that stop
  arriving. It also sees nothing for a muted chat, a chat that is open
  on the screen, or WhatsApp with notification previews off, and it
  shows a saved contact by name, not by number. WhatsApp and real RCS
  messages can't be tested on an emulator.
- **The app must keep targeting Android 14 (API 34).** Built for
  Android 17, it would get every code SMS three hours late
  ([`docs/DECISIONS.md`](docs/DECISIONS.md) D14).
- **After a restart, nothing is forwarded until the phone is unlocked
  once.** Whether an SMS that arrives before that unlock is forwarded
  afterwards has not been tested.
- **The build tools are pinned to 2024 versions** (Gradle 8.9, Android
  Gradle Plugin 8.5.2, Kotlin 2.0.20, SDK 34), the ones the app was tested
  with. An upgrade needs a full re-test on a device, so it hasn't been
  done. JDK 21 must be installed: Gradle 8.9 doesn't fetch it.
- **Dependencies aren't verified by checksum.** Their versions are
  pinned, the Gradle distribution is pinned by SHA-256, and CI checks the
  wrapper jar.
- **No automated tests of the screens.** The logic behind them is
  unit-tested; the screens themselves are checked by hand.

## Development

```sh
./gradlew :app:testDebugUnitTest                  # the Android app's unit tests
./gradlew :app:lintDebug :app:lintRelease         # Android Lint
node --test miniapp/test/*.test.js                # the Mini App's unit tests
node testvectors/generate-crypto-v1.mjs --check   # the crypto test vectors match their generator
```

| Path | Holds |
| ---- | ----- |
| `app/` | The Android app. |
| `miniapp/` | The Mini App, with its tests in `test/` and its deploy scripts in `host/`. |
| `testvectors/` | Encryption test vectors shared by both test suites. |
| `tools/make-icon.py` | Makes the launcher icons from `icon.jpeg`. |
| `docs/` | The design decisions the specification cites. |

The encrypted message format (v1) is permanent. A phone that is already
installed can't be updated, so the Mini App must keep reading it.

More documentation:

- [`ProjectDescription.md`](ProjectDescription.md): the design and its
  limits.
- [`Specification.md`](Specification.md): the full contract, covering
  delivery, rules, the encryption format and the Mini App.
- [`docs/DECISIONS.md`](docs/DECISIONS.md): the design decisions, with
  the reason for each.
- [`SETUP.md`](SETUP.md): the install runbook and the release build.
- [`CHANGELOG.md`](CHANGELOG.md): what changed in each version.
- [`AGENTS.md`](AGENTS.md) and [`CLAUDE.md`](CLAUDE.md): guidance for AI
  coding agents working in this repo.

## Contributing and reporting problems

- **A bug or an idea:** open an
  [issue](https://github.com/kevinraffaelli/OpenSMSForwarder/issues). Never
  paste a token, a key or the text of a real SMS.
- **A security problem:** report it privately, as
  [`SECURITY.md`](SECURITY.md) describes.
- **Code or documentation:** [`CONTRIBUTING.md`](CONTRIBUTING.md) has the
  checks to run and the rules that don't bend. Everyone taking part is
  expected to follow the [code of conduct](CODE_OF_CONDUCT.md).

## Responsible use

Use SMS Forwarder only with phones and SIM cards that are yours, or that
you have clear permission to manage. Forwarding another person's
messages without their consent is illegal in many countries.

With notification access, the app also reads the message notifications
of the phone's messaging app and of WhatsApp, and your rules run over
that person's private chats. Only messages that match a rule are
forwarded, but a broad rule will match personal messages. Their consent
must cover this, not only SMS.

SMS often carry login codes and other sensitive data. You are
responsible for how you set up, host and use this software, and for
keeping your key and your bot token safe.

## License

[MIT](LICENSE). You may use, change and share this project freely,
including commercially, as long as copies keep the copyright and license
notice. It comes as is, with no warranty, and the author is not liable
for any damage or misuse.

Parts that come from others:

- `miniapp/vendor/telegram-web-app.js` is Telegram's own script, copied
  unchanged and pinned by its SHA-256. It belongs to Telegram, carries no
  license text of its own, and is not covered by this project's MIT
  license.
- The Gradle wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/`) comes
  from the Gradle project, under the Apache License 2.0.
- The two icon shapes in `app/src/main/kotlin/dev/smsforwarder/ui/AppIcons.kt`
  come from Google's Material icons, under the Apache License 2.0.
- `icon.jpeg`, and the launcher icons made from it, were generated for
  this project with Google's generative AI. The file carries Google's
  content credentials, which say so.
- The libraries the build downloads keep their own licenses.

This project is not affiliated with Telegram.
