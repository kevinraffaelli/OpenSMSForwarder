# Contributing

Thanks for your interest in SMS Forwarder. It is a small project with one
maintainer, built to run for years on a phone nobody maintains, so it
changes slowly and on purpose. Bug reports, fixes, tests and
documentation are welcome. For anything larger, please open an issue
first so we can agree on the approach before you write code.

Security problems go through [`SECURITY.md`](SECURITY.md), never a public
issue.

## Set up

- **JDK 21**, installed where Gradle can find it. Gradle selects it for
  its daemon but doesn't download it.
- **Android SDK** with `platforms;android-34` and `build-tools;34.0.0`,
  found through `ANDROID_HOME` or `sdk.dir` in `local.properties`.
- **Node.js 20 or newer**, for the Mini App's tests. There is nothing to
  `npm install`: the project has no npm dependencies.
- Python 3.9+ with Pillow (`tools/requirements.txt`), only if you
  regenerate the launcher icon.

## Checks every change must pass

```sh
./gradlew :app:testDebugUnitTest                  # the Android app's unit tests
./gradlew :app:lintDebug :app:lintRelease         # Android Lint: 0 errors, 2 known MonochromeLauncherIcon warnings
./gradlew :app:assembleDebug                      # the debug APK builds
node --test miniapp/test/*.test.js                # the Mini App's unit tests
node testvectors/generate-crypto-v1.mjs --check   # the crypto test vectors match their generator
```

CI runs the same commands on every pull request
(`.github/workflows/ci.yml`).

What the automated checks don't cover:

- **The app's screens.** There are no instrumentation or Compose UI
  tests. If you change `ui/`, try it on an emulator or a phone and say in
  the pull request what you checked.
- **The Mini App in a browser.** Run
  `python3 -m http.server 8000 --bind 127.0.0.1` from the repo root, open
  `http://127.0.0.1:8000/miniapp/test/harness.html` and press **Run
  all**. Every case must say PASS.

## Rules that don't bend

These come from [`Specification.md`](Specification.md) and
[`AGENTS.md`](AGENTS.md). A pull request that breaks one won't be merged.

- **The v1 message format is permanent** (Specification §12.2). A phone
  that is already installed can't be updated, so the Mini App must keep
  reading everything it sends.
- **Test vectors are only ever added.** Change
  `testvectors/generate-crypto-v1.mjs`, then run it to regenerate
  `crypto-v1.json`. Never edit the JSON by hand, never change or remove
  an existing vector, and never produce vectors with either app's code.
- **Nothing leaves the phone unencrypted.** No free-text send, no second
  destination, link previews stay off.
- **Nothing about an SMS is stored or logged**: no history, no queue, no
  WorkManager, no log line with content, a key or the bot token.
- **No polling and no long-running service.** The manifest receiver is
  the only trigger.
- **Nothing that needs upkeep on the forwarder phone.**
- **`minSdk` stays 31.**
- **Toolchain and library versions are pinned** in Specification §1.
  Lint's "newer version available" checks are switched off for that
  reason. Propose an upgrade in an issue first: it needs a full re-test on
  a device.
- **The Mini App has no build step, no npm packages and no network
  requests.** Its only third-party code is the pinned copy of Telegram's
  script in `miniapp/vendor/`, which is never edited.
- **`telegram/`, `crypto/`, `rules/`, `domain/` and `sms/Forwarder.kt`
  stay free of `android.*` imports**, so their tests run on the host.

## Style

- Kotlin follows the official style (`kotlin.code.style=official`).
  `.editorconfig` has the basics. No formatter or linter is set up beyond
  Android Lint, so match the code around your change.
- Comments say why, and cite the rule they implement: `Specification §7`,
  or `docs/DECISIONS.md D8` for a numbered decision.
- Write tests next to the ones that exist. Pure-JVM code gets host tests.

## Documentation

- A change in behaviour goes into `Specification.md` in the same pull
  request.
- A new design decision gets a new number in
  [`docs/DECISIONS.md`](docs/DECISIONS.md). Old numbers aren't reused.
- Add a line to [`CHANGELOG.md`](CHANGELOG.md).
- If you change a deployed Mini App file (`index.html`, `app.js`,
  `crypto.js`, `quiet.js`, `style.css`), say so in the pull request:
  everyone who publishes a copy has to redeploy it.

## Keep personal details out

No real bot tokens, keys, chat IDs, Mini App URLs, phone numbers, SMS
text, APK hashes or home-directory paths, in code, tests, docs or commit
messages. Use placeholders such as
`https://<worker>.<subdomain>.workers.dev/`.

## Good places to start

The README's "Known limitations" lists what is missing. Help is welcome
with:

- moving the UI text into string resources, so the app can be translated;
- Compose UI tests;
- upgrading the pinned toolchain, with the device re-test that needs;
- a themed (monochrome) launcher icon, which needs a vector drawing;
- checking the deploy scripts and the Mini App on macOS and on Telegram
  for iOS.

## License

By contributing you agree that your work is released under the project's
[MIT license](LICENSE).
