**What this changes, and why**


**Checks** (see `CONTRIBUTING.md`)

- [ ] `./gradlew :app:testDebugUnitTest :app:lintDebug :app:lintRelease` passes
- [ ] `node --test miniapp/test/*.test.js` passes
- [ ] `node testvectors/generate-crypto-v1.mjs --check` passes
- [ ] Behaviour changes are in `Specification.md`, and `CHANGELOG.md` has a line
- [ ] No secrets or personal details: no token, key, real Mini App URL, chat, or SMS text
- [ ] If a deployed Mini App file changed (`index.html`, `app.js`, `crypto.js`, `quiet.js`, `style.css`), the PR says so: published copies need a redeploy
