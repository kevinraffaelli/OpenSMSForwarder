# SETUP.md — install runbook

The full checklist for putting SMS Forwarder on a forwarder phone and
keeping it running. [`README.md`](README.md) has the short version, with a
debug build. This file adds the signed release build, the acceptance
checks and what to do afterwards. `Specification.md` holds the rules
behind each step (the §-numbers below).

Never type the production bot token or key anywhere but on the two
phones and in your password manager.

## 1. Before the visit

- [ ] **Mini App published** at your own address, for example
      `https://<worker>.<subdomain>.workers.dev/` (§13.6).
      `miniapp/host/verify.sh <that URL>` prints `ALL PASS`.
- [ ] **Its address stays yours** (§9 item 8). A `workers.dev` name has
      no domain to renew: keep the Cloudflare account, with two-factor
      authentication on, and never rename or delete the Worker or
      change the account's `workers.dev` subdomain. Either changes the
      URL stored on the forwarder phone. With a domain of your own,
      turn on auto-renew.
- [ ] **Production bot created**: @BotFather → `/newbot`. Keep the token
      only in the @BotFather chat until you paste it on the phone. Set
      no menu button and no Main Mini App (§10, §13.6).
- [ ] **Two-step verification is on** for your Telegram account (§9
      item 7).
- [ ] **Key generated**: `openssl rand -hex 32`, saved in a password
      manager (§12.1). It never goes through Telegram.
- [ ] **Release APK built**, with its SHA-256 noted (section 4).
- [ ] **Keystore backed up**, with its password (section 4). An update
      signed with another key can't be installed over the app: it needs
      an uninstall, which wipes the token, key and rules.
- [ ] **The phone's user has agreed**, if the phone is in someone else's
      everyday use ([`README.md`](README.md), "Responsible use"). If you
      will turn on the notification reader (section 2, step 6), they
      agreed to that too: the rules then also run over their chats in
      the messaging app and in WhatsApp.
- [ ] A laptop with `adb`, the APK and a USB data cable. A second phone
      to send test SMSs.

## 2. On site

`adb` is in the Android SDK's `platform-tools` folder. If it isn't on
your PATH, use `$ANDROID_HOME/platform-tools/adb`.

1. On the forwarder phone: **Settings → About phone**, tap **Build
   number** seven times, then **System → Developer options → USB
   debugging** on. Connect it and accept the prompt.

   ```sh
   adb devices    # lists the phone as "device"
   ```

2. Check the APK against the SHA-256 you noted (section 4), then install
   it **with adb**:

   ```sh
   sha256sum app/build/outputs/apk/release/app-release.apk
   adb install app/build/outputs/apk/release/app-release.apk
   ```

   - Don't install from a browser, a chat or a file manager. Play
     Protect's enhanced fraud protection blocks installs from those
     sources for apps that ask for `RECEIVE_SMS`. Google names only
     those sources, and adb isn't one of them.
   - Google's developer verification allows an app from an unregistered
     developer only through adb or an "advanced flow". Its published
     schedule starts on 2026-09-30 in Brazil, Indonesia, Singapore and
     Thailand, and elsewhere from 2027
     (<https://developer.android.com/developer-verification>).
   - If a debug build is already installed, its signature differs.
     `adb uninstall dev.smsforwarder` wipes its config: decide first.
   - If Play Protect asks to scan the app, or warns about it, that is
     your call.

3. **Open the app once.** A fresh install gets no broadcasts, so no SMS,
   until it has been opened.

4. On the **Setup** screen, do `Specification.md` §4 steps 1–6: token →
   **Save & check token**; `/start` to the bot, then **Detect chat**;
   the Mini App URL; the key; **Send test message**. On your own phone
   open **Part 1** (the Mini App asks for the key once) and **Part 3**.
   The key ID must be the same on both phones.

5. The §9 checklist. The Setup screen shows the first three live:
   - SMS permission. After an adb install the normal prompt appeared on
     an Android 17 emulator. If Android refuses it, open **App info →
     ⋮ → Allow restricted settings**, then grant it (§9 item 1).
   - Battery → **Unrestricted**.
   - **Pause app activity if unused** → off.
   - The screen lock can stay on (§9 item 4, `docs/DECISIONS.md` D12).
     After a restart nothing is forwarded until the phone has been
     unlocked once. Leave a SIM PIN off if you can.

   The same over adb, with `P=dev.smsforwarder`:

   ```sh
   adb shell sha256sum "$(adb shell pm path --user 0 $P | sed 's/^package://')"   # the APK SHA-256 you noted
   adb shell dumpsys package $P | grep -E 'RECEIVE_SMS: granted|stopped='           # granted=true, stopped=false
   adb shell dumpsys deviceidle whitelist | grep $P                                 # user,dev.smsforwarder,<uid>
   adb shell appops get $P AUTO_REVOKE_PERMISSIONS_IF_UNUSED                        # ignore
   ```

6. **Optional: messages that aren't SMS** (§14). An RCS chat never
   reaches the app as an SMS, and Android 17 holds back code SMS in an
   auto-fill format for three hours. With notification access the app
   also reads the message notifications of the phone's messaging app
   and of WhatsApp:

   ```sh
   adb shell cmd notification allow_listener $P/$P.notify.MessageNotificationListener
   adb shell cmd appops set --user 0 $P RECEIVE_SENSITIVE_NOTIFICATIONS allow
   ```

   - The second command lets the app see one-time codes, which Android
     15 and later hide from notification readers. Only adb can set it.
     It takes effect when the reader is next bound: **restart the phone
     and unlock it**, or turn notification access off and on.
   - The Setup screen's card "Messages that aren't SMS" must then show
     "Notification access: on" and "One-time codes in notifications:
     readable". Over adb:

     ```sh
     adb shell "settings get secure enabled_notification_listeners | tr ':' '\n' | grep $P"   # the listener's name
     adb shell appops get $P RECEIVE_SENSITIVE_NOTIFICATIONS                                   # allow
     ```

   - On the phone, the messaging app's and WhatsApp's notifications must
     be on, with WhatsApp's previews showing the text. A muted chat is
     not read.

7. On the **Rules** screen, add the rules. Then turn **Forward SMS** on.

8. Run the acceptance checks. Send the SMSs from the second phone, **as
   plain SMS**: if both phones use RCS chats, the text box says "RCS
   message" and the test travels as RCS, which only the notification
   reader forwards. Turn RCS chats off on the sending phone for these
   checks.
   - A matching SMS arrives as "🔒 Encrypted SMS" and decrypts in the
     Mini App with the right sender, time and text.
   - A non-matching SMS produces nothing.
   - A long SMS (more than one part) shows **Part 1** and **Part 2**.
   - Restart the forwarder phone, unlock it once, then send a matching
     SMS: it arrives.
   - Turn off Wi-Fi and mobile data (not airplane mode, which also
     blocks SMS) and send a matching SMS: the status line shows "Can't
     reach Telegram". Turn the data back on.
   - With **Forward SMS** off, nothing is forwarded. Turn it back on.

   With the notification reader on (step 6), also:
   - An RCS message that matches arrives once, and opens with "Message
     from" as its first line.
   - A plain SMS still arrives once, with "SMS from".
   - A message that looks like a one-time code arrives readable. If
     nothing arrives, the app-op isn't in effect: check it, then restart
     the phone.
   - A WhatsApp message that matches arrives once, with "WhatsApp from".
     One that matches no rule produces nothing.
   - After a restart and one unlock, an RCS message still arrives.

9. Turn **USB debugging** off. Don't force-stop the app (§9 item 6).

## 3. Afterwards

- **What stops forwarding** (§7, §9): the switch off; the token revoked
  in @BotFather; the bot blocked; the key or the Mini App URL removed;
  Telegram rejecting the encrypted message (you get a failure notice);
  no network; the phone off; a force-stop; a restart, until the phone
  is unlocked once (and a SIM PIN, until it is entered). A failed SMS
  is dropped, never sent later.
- **What stops the notification reader** (§14.6), while SMS forwarding
  carries on: notification access taken away; **Reset app preferences**
  in Android's settings, which resets the one-time-code setting; the
  messaging app's or WhatsApp's notifications turned off, a muted chat,
  or WhatsApp's previews turned off; an update of Android, the
  messaging app or WhatsApp that changes what a notification holds.
  Putting the setting back needs adb, so a visit.
- **Codes that arrive three hours late** are SMS in an auto-fill format
  that Android 17 holds back from apps. The notification reader is what
  forwards them at once.
- **The phone's user.** If the phone is in everyday use by someone who
  doesn't operate the app, they agreed to it before the install. Tell
  them the app has to stay: Android or Play Protect may show them a
  prompt or a warning about it, and removing or force-stopping it ends
  the forwarding.
- **Replacing the key needs a visit** (§12.1): **Remove key**, save the
  new key, enter it in the Mini App too, **Send test message**, then
  turn **Forward SMS** on again. The Mini App keeps the old key, so
  earlier messages stay readable.
- **Keys in the Mini App** (§13.3). A phone holds 9 keys. On Telegram
  for Android a forgotten key keeps its place: when the storage is full,
  use **Erase all keys** on the Key screen, then add the keys you need
  again. A new phone, or a reinstalled Telegram, needs the key typed in
  again from the password manager: Android doesn't restore it.
- **Updating the Mini App** needs no visit: `miniapp/host/stage.sh` into
  a new folder outside the repo, upload it to the same Worker, then
  `verify.sh` must print `ALL PASS` (§13.6).
- **Moving the Mini App to another host**: keep the old URL and make it
  answer with an HTTP 301 redirect to the new one (§13.6). The URL on
  the forwarder phone can't change without a visit.
- **Clean up a test setup**, if you tried things out with a test bot and
  a test key first: **Erase all keys** in the test bot's Mini App;
  revoke the test bot (@BotFather → `/mybots` → the bot → **API Token**
  → **Revoke**, or `/deletebot`); delete any test secrets on the build
  machine (the opt-in `PreflightProbe` test reads its own from
  `~/.config/smsforwarder/`).

## 4. The release APK

Signed, not debuggable, no R8 (`docs/DECISIONS.md` D2). The app version
is in `app/build.gradle.kts` (`versionName`, `versionCode`).

**Signing key, once.** Run this in your own terminal:

```sh
mkdir -p ~/keys && chmod 700 ~/keys
keytool -genkeypair -v -keystore ~/keys/smsforwarder-release.jks -alias smsforwarder \
    -keyalg RSA -keysize 4096 -validity 36500
```

Then put these four lines in `~/.gradle/gradle.properties` (`chmod 600`),
never in the repo. Use the full path, not `~`. The keystore has one
password for both entries. Keep it to ASCII without `\`.

```properties
smsforwarder.release.storeFile=/home/<you>/keys/smsforwarder-release.jks
smsforwarder.release.storePassword=<password>
smsforwarder.release.keyAlias=smsforwarder
smsforwarder.release.keyPassword=<password>
```

**Build and check.**

```sh
./gradlew :app:assembleRelease
$ANDROID_HOME/build-tools/34.0.0/apksigner verify --verbose --print-certs \
    app/build/outputs/apk/release/app-release.apk       # the certificate's SHA-256
$ANDROID_HOME/build-tools/34.0.0/aapt2 dump badging \
    app/build/outputs/apk/release/app-release.apk | grep -c application-debuggable   # 0
sha256sum app/build/outputs/apk/release/app-release.apk  # the APK's SHA-256
```

Without the four properties the build still works, but the release APK
comes out unsigned and can't be installed.

**Write these down, outside the repo**, for example next to the
keystore:

| Item                        | Why you need it                                                   |
| --------------------------- | ----------------------------------------------------------------- |
| Version and build date      | To know which build is on the phone.                              |
| APK SHA-256                 | You check the file against it before installing (section 2).      |
| Signing certificate SHA-256 | Every later build must show the same one, or it can't be updated. |
| Install date                | For your own records.                                             |

`build/` is not kept by git and a rebuild may give a different file:
copy the APK next to the keystore once it is built.

## 5. The build machine

- **JDK 21** installed somewhere Gradle can find it (Android Studio's
  JBR, or `sudo apt install openjdk-21-jdk`). The repo selects it for
  the Gradle daemon, so plain `./gradlew` works with any default `java`.
  Gradle doesn't download it.
- **Android SDK** with `platform-tools`, `platforms;android-34` and
  `build-tools;34.0.0`, found through `ANDROID_HOME` or `sdk.dir` in
  `local.properties`.
- **Node.js ≥ 20**, only for the Mini App's tests.
- The Gradle wrapper is in the repo. Versions are in `Specification.md`
  §1; the build, test and lint commands are in [`README.md`](README.md)
  ("Development") and [`CONTRIBUTING.md`](CONTRIBUTING.md).

| Symptom                                           | Fix                                                                    |
| ------------------------------------------------- | ---------------------------------------------------------------------- |
| Gradle finds no Java installation for its daemon  | Install JDK 21 (above).                                                |
| `SDK location not found`                          | Set `sdk.dir` in `local.properties`, or `ANDROID_HOME`.                |
| `Release signing is half configured`              | Add the property the message names to `~/.gradle/gradle.properties`.   |
| `adb devices` shows `unauthorized`                | Unlock the phone and accept the USB debugging prompt.                  |
| `adb devices` shows nothing                       | Use a USB cable that carries data; check that USB debugging is on.     |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE`              | Another build with a different signature is installed (section 2).     |
| `INSTALL_PARSE_FAILED_NO_CERTIFICATES`            | The APK is unsigned: add the signing properties and rebuild.           |
| A test message arrives on the phone, nothing is forwarded, no error | It went as RCS or MMS, not SMS (section 2, step 8).  |
| A code isn't forwarded from a notification, other texts are          | The one-time-code setting isn't in effect (section 2, step 6). |
