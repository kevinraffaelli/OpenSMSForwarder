// Mini App harness (test only, never deployed; Specification §13.1).
//
// Frames the real ../index.html with Telegram-style launch parameters and
// answers its web_app_secure_storage_* postMessages the way Telegram for
// Android does (Specification §11, §13.3), from an in-memory store this page
// controls: at most 10 items (QUOTA_EXCEEDED), a removed item reads back as
// the string "null" and keeps its place until the storage is cleared, and
// restore asks nobody. The store holds key_<keyId> items and the names item,
// the list behind the key screen. Payloads come from
// testvectors/crypto-v1.json. Results show PASS/FAIL only: this page never
// displays or logs keys or plaintext.

import { ERROR_MESSAGES, decodePayload } from '../crypto.js';
import { MAX_ITEMS, MAX_KEYS, NAMES_ITEM, errorText, itemName, messageMeta } from '../app.js';

const $ = (id) => document.getElementById(id);
const vectors = await (await fetch('../../testvectors/crypto-v1.json')).json();
const keyOf = (name) => vectors.keys[name];

const THEMES = {
  light: { bg_color: '#ffffff', text_color: '#000000', hint_color: '#707579', link_color: '#3390ec',
    button_color: '#3390ec', button_text_color: '#ffffff', secondary_bg_color: '#f4f4f5' },
  dark: { bg_color: '#212121', text_color: '#ffffff', hint_color: '#aaaaaa', link_color: '#8774e1',
    button_color: '#8774e1', button_text_color: '#ffffff', secondary_bg_color: '#181818' },
};
const ALLOWED_RESOURCES = new Set(
  ['style.css', 'quiet.js', 'vendor/telegram-web-app.js', 'app.js', 'crypto.js'].map(
    (p) => new URL(`../${p}`, location.href).pathname,
  ),
);
/** What must never be left in the page's DOM or in any browser storage. */
const SECRETS = Object.values(vectors.keys).flatMap((k) => [k.hex, k.hex.toUpperCase()]);
/** The start of each key: enough to spot key material in a name, a field or the DOM. */
const KEY_STARTS = Object.values(vectors.keys).map((k) => k.hex.slice(0, 16));
const hasKeyStart = (text) => {
  const flat = String(text).toLowerCase().replace(/[\s-]/g, '');
  return KEY_STARTS.some((start) => flat.includes(start));
};
const PLAINTEXTS = vectors.valid.map((v) => v.plaintext).filter((p) => p.length >= 8);

// ---- Cases -------------------------------------------------------------------------

const keyIdOf = (payload) => {
  try {
    return decodePayload(payload).keyId;
  } catch {
    return undefined;
  }
};

const cases = [];
for (const v of vectors.valid) {
  cases.push({ name: v.name, m: v.payload, key: v.key, expect: { screen: 'message', text: v.plaintext, meta: messageMeta({ part: v.part, parts: v.parts, keyId: keyOf(v.key).id }) } });
}
for (const v of vectors.invalid) {
  const text = ERROR_MESSAGES[v.error].replace('{keyId}', keyIdOf(v.payload) ?? '');
  // No key for the payload's ID on this phone: the entry screen.
  const screen = v.error === 'keyMismatch' ? 'entry' : 'error';
  cases.push({ name: v.name, m: v.payload, key: v.key, expect: { screen, code: v.error, text, enterKey: false } });
}
const v1 = vectors.valid.find((v) => v.key === 'k1');
const id1 = keyOf('k1').id;
const id0 = keyOf('k0').id;
const hex1 = keyOf('k1').hex;
const hex0 = keyOf('k0').hex;
const typed1 = hex1.toUpperCase().replace(/(.{8})/g, '$1 ');
const incomplete = { screen: 'error', code: 'badBase64', text: errorText('badBase64') };
cases.push(
  // Runs after the valid cases, so Telegram's script has an m in session storage to merge back in.
  { name: 'no m (after earlier loads)', m: null, key: v1.key, expect: { screen: 'keys' } },
  { name: 'm empty', m: '', key: v1.key, expect: incomplete },
  { name: 'm with %2B', m: `%2B${v1.payload.slice(1)}`, key: v1.key, expect: incomplete },
  { name: 'm with +', m: `+${v1.payload.slice(1)}`, key: v1.key, expect: incomplete },
);
const missing = { screen: 'entry', code: 'keyMismatch', text: errorText('keyMismatch', id1) };
const opened = { screen: 'message', text: v1.plaintext, meta: messageMeta({ part: v1.part, parts: v1.parts, keyId: id1 }) };
const modeCases = [
  { mode: 'absent', expect: missing },
  { mode: 'restorable', expect: opened },
  { mode: 'restoreDeclined', expect: missing },
  { mode: 'nullString', expect: missing },
  { mode: 'full', expect: missing },
  { mode: 'invalid', expect: { screen: 'error', code: 'invalidStoredKey', text: errorText('invalidStoredKey', id1), enterKey: true } },
  { mode: 'failed', expect: { screen: 'error', code: 'storageFailed', text: errorText('storageFailed') } },
  { mode: 'silent', expect: { screen: 'error', code: 'storageTimeout', text: errorText('storageTimeout') } },
].map((c) => ({ name: `${v1.name} / ${c.mode}`, m: v1.payload, key: v1.key, ...c }));
const versionCase = { name: `${v1.name} / Telegram 8.0`, m: v1.payload, key: v1.key, version: '8.0', expect: { screen: 'error', code: 'update', text: errorText('update') } };

// ---- Flows: drive the page like the owner ----------------------------------------------

/** The stored form of a key list: [keyId, name] pairs (Specification §13.3). */
const names = (...list) => JSON.stringify(list);
const item0 = itemName(id0);
const item1 = itemName(id1);
/** Nine listed keys and the names item: as full as the page ever fills the storage. */
const nineIds = Array.from({ length: MAX_KEYS }, (_, i) => `0000000${i}`);
const nineRows = nineIds.map((id, i) => [`Key ${i + 1}`, id]);
const nineItems = {
  ...Object.fromEntries(nineIds.map((id) => [itemName(id), 'f'.repeat(64)])),
  [NAMES_ITEM]: JSON.stringify(nineIds.map((id, i) => [id, `Key ${i + 1}`])),
};

/**
 * `steps(page)` drives the page; `page` has the helpers of pageDriver below and
 * collects problems. `items` are put in the store before the page loads, and
 * `removed` names items removed earlier, which still hold their places. Only a
 * case with `erases` may clear the storage.
 */
const flowCases = [
  {
    name: 'entry: the right key is saved, listed as Key 1, and opens the message',
    m: v1.payload, key: v1.key, mode: 'absent', expect: opened,
    async steps(page) {
      page.want('entry', 'keyMismatch');
      page.wantText('entry-note', errorText('keyMismatch', id1));
      page.wantText('entry-label', errorText('enterKeyFor', id1));
      page.type('entry-input', typed1);
      await page.click('entry-save');
      page.want('message');
      page.wantText('msg-note', '');
      page.wantStored(item1, hex1);
      page.wantStored(NAMES_ITEM, names([id1, 'Key 1']));
      // The key is saved before the list.
      page.wantCalls([`get ${item1}`, 'get names', `save ${item1}`, 'save names']);
    },
  },
  {
    name: 'entry: a typed name is listed; Enter in the name field moves to the key field',
    m: v1.payload, key: v1.key, mode: 'absent', expect: opened,
    async steps(page) {
      page.type('entry-name', '  Home phone ');
      await page.enter('entry-name');
      page.wantFocus('entry-input');
      page.want('entry', 'keyMismatch');
      page.wantCalls([`get ${item1}`]);
      page.type('entry-input', hex1);
      await page.enter('entry-input');
      page.want('message');
      page.wantStored(NAMES_ITEM, names([id1, 'Home phone']));
    },
  },
  {
    name: 'entry: a key with another ID is refused (Enter key); the name stays',
    m: v1.payload, key: v1.key, mode: 'absent', expect: { screen: 'entry', code: 'keyMismatch' },
    async steps(page) {
      page.type('entry-name', 'Home phone');
      page.type('entry-input', hex0);
      await page.enter('entry-input');
      page.want('entry', 'keyMismatch');
      page.wantText('entry-status', errorText('wrongKeyId', id1, id0));
      page.wantEmpty('entry-input');
      page.wantValue('entry-name', 'Home phone');
      page.wantStored(item1, undefined);
      page.wantCalls([`get ${item1}`]);
      page.type('entry-input', 'not a key');
      await page.click('entry-save');
      page.wantText('entry-status', errorText('badKey'));
      page.wantCalls([`get ${item1}`]);
    },
  },
  {
    name: 'entry: a key typed as the name is refused and removed from the page',
    m: v1.payload, key: v1.key, mode: 'absent', expect: { screen: 'entry', code: 'keyMismatch' },
    async steps(page) {
      page.type('entry-name', hex1.slice(0, 24));
      page.type('entry-input', hex1);
      await page.click('entry-save');
      page.want('entry', 'keyMismatch');
      page.wantText('entry-status', errorText('nameIsKey'));
      page.wantEmpty('entry-name');
      page.wantEmpty('entry-input');
      page.wantStored(item1, undefined);
      page.wantCalls([`get ${item1}`]);
    },
  },
  {
    name: 'entry: storage full',
    m: v1.payload, key: v1.key, mode: 'full', expect: { screen: 'entry', code: 'keyMismatch' },
    async steps(page) {
      page.type('entry-input', hex1);
      await page.click('entry-save');
      page.want('entry', 'keyMismatch');
      page.wantText('entry-status', errorText('storageFull'));
      page.wantStored(item1, undefined);
      page.wantStored(NAMES_ITEM, undefined);
    },
  },
  {
    name: "entry: the list can't be written → the message opens, with a note",
    m: v1.payload, key: v1.key, mode: 'namesFail', expect: opened,
    async steps(page) {
      page.type('entry-name', 'Home phone');
      page.type('entry-input', hex1);
      await page.click('entry-save');
      page.want('message');
      page.wantText('msg-note', errorText('savedUnlisted', id1));
      page.wantStored(item1, hex1);
      page.wantStored(NAMES_ITEM, undefined);
      page.wantCalls([`get ${item1}`, 'get names', `save ${item1}`, 'save names']);
    },
  },
  {
    name: 'invalid stored key → Enter key → entry → message',
    m: v1.payload, key: v1.key, mode: 'invalid', expect: opened,
    async steps(page) {
      page.want('error', 'invalidStoredKey');
      await page.click('enter-key');
      page.want('entry', 'invalidStoredKey');
      page.wantText('entry-note', errorText('invalidStoredKey', id1));
      page.type('entry-input', hex1);
      await page.click('entry-save');
      page.want('message');
      page.wantStored(item1, hex1);
      page.wantStored(NAMES_ITEM, names([id1, 'Key 1']));
    },
  },
  {
    name: 'entry: leaving the screen clears the typed key and name',
    m: v1.payload, key: v1.key, mode: 'absent', expect: { screen: 'keys' },
    async steps(page) {
      page.type('entry-name', 'Home phone');
      page.type('entry-input', hex1);
      await page.click('key-button');
      page.want('keys');
      page.wantEmpty('entry-input');
      page.wantEmpty('entry-name');
      page.wantVisible('back', true);
      page.wantRows([]);
    },
  },
  {
    name: 'keys: Add with a name, Add left blank, a name in use, rename, a key as the name',
    m: null, key: null, mode: 'absent', expect: { screen: 'keys' },
    async steps(page) {
      page.want('keys');
      page.wantVisible('back', false);
      page.wantRows([]);
      page.wantVisible('key-list-empty', true);
      page.type('add-input', 'zz');
      await page.click('add');
      page.wantText('add-status', errorText('badKey'));
      page.wantCalls(['get names']);

      page.type('add-name', ' Home phone ');
      await page.enter('add-name');
      page.wantFocus('add-input');
      page.type('add-input', hex0);
      await page.enter('add-input');
      page.wantText('add-status', errorText('saved', id0, undefined, 'Home phone'));
      page.wantEmpty('add-input');
      page.wantEmpty('add-name');
      page.wantStored(item0, hex0);
      page.wantRows([['Home phone', id0]]);
      page.wantVisible('key-list-empty', false);
      // The key is saved before the list.
      page.wantCalls(['get names', 'get names', `save ${item0}`, 'save names']);

      page.type('add-input', typed1);
      await page.click('add');
      page.wantText('add-status', errorText('saved', id1, undefined, 'Key 1'));
      page.wantRows([['Home phone', id0], ['Key 1', id1]]);
      page.wantStored(item1, hex1);
      page.wantStored(NAMES_ITEM, names([id0, 'Home phone'], [id1, 'Key 1']));

      // A refused Add leaves an open Forget confirmation alone.
      await page.clickRow(id0);
      page.wantConfirmUnder(id0);
      page.type('add-name', 'Home phone');
      page.type('add-input', hex1);
      await page.click('add');
      page.wantText('add-status', errorText('duplicateName', undefined, undefined, 'Home phone'));
      page.wantValue('add-name', 'Home phone');
      page.wantEmpty('add-input');
      page.wantRows([['Home phone', id0], ['Key 1', id1]]);
      page.wantVisible('forget-confirm', true);
      page.wantConfirmUnder(id0);

      // An Add that changes the list draws the rows again and withdraws the confirmation.
      page.type('add-name', 'Office');
      page.type('add-input', hex1);
      await page.click('add');
      page.wantText('add-status', errorText('saved', id1, undefined, 'Office'));
      page.wantRows([['Home phone', id0], ['Office', id1]]);
      page.wantVisible('forget-confirm', false);
      page.wantConfirmUnder(null);
      page.wantStored(item0, hex0);

      page.type('add-name', hex0);
      page.type('add-input', hex0);
      await page.click('add');
      page.wantText('add-status', errorText('nameIsKey'));
      page.wantEmpty('add-name');
      page.wantEmpty('add-input');
      page.wantStored(NAMES_ITEM, names([id0, 'Home phone'], [id1, 'Office']));
    },
  },
  {
    name: 'keys: the list of stored names; Forget from a row (cancel, confirm)',
    m: null, key: null, mode: 'absent', expect: { screen: 'keys' },
    items: { [item0]: hex0, [item1]: hex1, [NAMES_ITEM]: names([id0, 'Home phone'], [id1, 'Key 1']) },
    async steps(page) {
      page.wantRows([['Home phone', id0], ['Key 1', id1]]);
      page.wantVisible('key-list-empty', false);
      await page.clickRow(id0);
      page.wantVisible('forget-confirm', true);
      page.wantConfirmUnder(id0);
      page.wantText('forget-text', errorText('confirmForgetNamed', id0, undefined, 'Home phone'));
      // The list is one item: no call per row, and none before the owner confirms.
      page.wantCalls(['get names']);
      await page.click('forget-no');
      page.wantVisible('forget-confirm', false);
      page.wantConfirmUnder(null);
      page.wantStored(item0, hex0);
      page.wantRows([['Home phone', id0], ['Key 1', id1]]);

      await page.clickRow(id0);
      await page.click('forget-yes');
      page.wantVisible('forget-confirm', false);
      page.wantText('list-status', errorText('forgottenNamed', id0, undefined, 'Home phone'));
      page.wantRows([['Key 1', id1]]);
      page.wantStored(item0, undefined);
      page.wantStored(item1, hex1);
      page.wantStored(NAMES_ITEM, names([id1, 'Key 1']));
      // The key is removed before the list is saved.
      page.wantCalls(['get names', `remove ${item0}`, 'get names', 'save names']);

      await page.clickRow(id1);
      await page.click('forget-yes');
      page.wantRows([]);
      page.wantVisible('key-list-empty', true);
      page.wantStored(NAMES_ITEM, '[]');
    },
  },
  {
    name: "keys: a key that isn't listed is forgotten by its typed ID (cancel, confirm, missing, bad ID)",
    m: null, key: v1.key, mode: 'present', expect: { screen: 'keys' },
    async steps(page) {
      page.wantRows([]);
      page.wantVisible('key-list-empty', true);
      page.type('forget-input', ` ${id1.toUpperCase()} `);
      await page.click('forget');
      page.wantVisible('forget-confirm', true);
      page.wantConfirmUnder(null);
      page.wantText('forget-text', errorText('confirmForget', id1));
      await page.click('forget-no');
      page.wantVisible('forget-confirm', false);
      page.wantStored(item1, hex1);

      await page.click('forget');
      await page.click('forget-yes');
      page.wantVisible('forget-confirm', false);
      page.wantText('forget-status', errorText('forgotten', id1));
      page.wantEmpty('forget-input');
      page.wantStored(item1, undefined);
      page.wantStored(NAMES_ITEM, undefined);

      page.type('forget-input', id1);
      await page.click('forget');
      page.wantText('forget-status', errorText('noSuchKey', id1));
      page.wantVisible('forget-confirm', false);
      page.type('forget-input', 'xyz');
      await page.enter('forget-input');
      page.wantText('forget-status', errorText('badKeyId'));
    },
  },
  {
    name: "keys: the list can't be written → saved, but not listed",
    m: null, key: null, mode: 'namesFail', expect: { screen: 'keys' },
    async steps(page) {
      page.type('add-name', 'Home phone');
      page.type('add-input', hex1);
      await page.click('add');
      page.want('keys');
      page.wantText('add-status', errorText('savedUnlisted', id1));
      page.wantRows([]);
      page.wantStored(item1, hex1);
      page.wantStored(NAMES_ITEM, undefined);
    },
  },
  {
    name: 'keys: a corrupt list reads as empty and the next Add overwrites it',
    m: null, key: null, mode: 'absent', expect: { screen: 'keys' },
    items: { [item0]: hex0, [NAMES_ITEM]: '{"oops"' },
    async steps(page) {
      page.wantRows([]);
      page.type('add-input', hex1);
      await page.click('add');
      page.wantRows([['Key 1', id1]]);
      page.wantStored(NAMES_ITEM, names([id1, 'Key 1']));
      page.wantStored(item0, hex0);
    },
  },
  {
    name: 'keys: 9 listed keys → full, with no write',
    m: null, key: null, mode: 'absent', expect: { screen: 'keys' }, items: nineItems,
    async steps(page) {
      page.wantRows(nineRows);
      page.type('add-input', hex1);
      await page.click('add');
      page.wantText('add-status', errorText('storageFull'));
      page.wantRows(nineRows);
      page.wantStored(item1, undefined);
      page.wantCalls(['get names', 'get names']);
    },
  },
  {
    name: "keys: Add with storage full of keys that aren't listed",
    m: null, key: null, mode: 'full', expect: { screen: 'keys' },
    async steps(page) {
      page.type('add-input', hex1);
      await page.click('add');
      page.wantText('add-status', errorText('storageFull'));
      page.wantStored(item1, undefined);
      page.wantStored(NAMES_ITEM, undefined);
    },
  },
  {
    name: 'keys: forgetting a key frees no place (Telegram for Android)',
    m: null, key: null, mode: 'absent', expect: { screen: 'keys' }, items: nineItems,
    async steps(page) {
      await page.clickRow(nineIds[0]);
      await page.click('forget-yes');
      page.wantRows(nineRows.slice(1));
      page.wantStored(itemName(nineIds[0]), undefined);
      page.type('add-input', hex1);
      await page.click('add');
      // Eight rows, yet Telegram refuses a new item: the forgotten key still holds its place.
      page.wantText('add-status', errorText('storageFull'));
      page.wantRows(nineRows.slice(1));
      page.wantStored(item1, undefined);
      page.wantCalls(['get names', `remove ${itemName(nineIds[0])}`, 'get names', 'save names', 'get names', `save ${item1}`]);
    },
  },
  {
    name: 'keys: Erase all keys (cancel, confirm) empties the list and the storage',
    m: null, key: null, mode: 'absent', expect: { screen: 'keys' }, erases: true,
    items: { [item0]: hex0, [item1]: hex1, [NAMES_ITEM]: names([id0, 'Home phone'], [id1, 'Key 1']) },
    removed: [itemName(nineIds[0])],
    async steps(page) {
      page.wantRows([['Home phone', id0], ['Key 1', id1]]);
      page.wantVisible('erase-confirm', false);
      // One confirmation at a time: Erase withdraws Forget's, and Forget withdraws Erase's.
      await page.clickRow(id0);
      page.wantConfirmUnder(id0);
      await page.click('erase');
      page.wantVisible('forget-confirm', false);
      page.wantConfirmUnder(null);
      page.wantVisible('erase-confirm', true);
      page.wantText('erase-text', errorText('confirmErase'));
      await page.clickRow(id1);
      page.wantVisible('erase-confirm', false);
      page.wantConfirmUnder(id1);
      await page.click('erase');
      // Nothing is asked of the storage before the owner confirms.
      page.wantCalls(['get names']);
      await page.click('erase-no');
      page.wantVisible('erase-confirm', false);
      page.wantText('erase-status', '');
      page.wantRows([['Home phone', id0], ['Key 1', id1]]);
      page.wantStored(item0, hex0);
      page.wantStored(NAMES_ITEM, names([id0, 'Home phone'], [id1, 'Key 1']));
      page.wantCalls(['get names']);

      await page.click('erase');
      await page.click('erase-yes');
      page.want('keys');
      page.wantVisible('erase-confirm', false);
      page.wantText('erase-status', errorText('erased'));
      page.wantRows([]);
      page.wantVisible('key-list-empty', true);
      page.wantStored(item0, undefined);
      page.wantStored(item1, undefined);
      page.wantStored(NAMES_ITEM, undefined);
      page.wantUsed(0);
      // The storage is emptied, then the list is read back.
      page.wantCalls(['get names', 'clear', 'get names']);
    },
  },
  {
    name: 'keys: every place held by forgotten keys → full → Erase all keys → Add works',
    m: null, key: null, mode: 'absent', expect: { screen: 'keys' }, erases: true,
    items: { [item0]: hex0 }, removed: nineIds.map((id) => itemName(id)),
    async steps(page) {
      // What the phone showed after the quota test: nothing listed, and no room for a new key.
      page.wantRows([]);
      page.wantVisible('key-list-empty', true);
      page.wantUsed(MAX_ITEMS);
      page.type('add-name', 'Home phone');
      page.type('add-input', hex1);
      await page.click('add');
      page.wantText('add-status', errorText('storageFull'));
      page.wantStored(item1, undefined);
      page.wantStored(NAMES_ITEM, undefined);

      await page.click('erase');
      await page.click('erase-yes');
      page.wantText('erase-status', errorText('erased'));
      page.wantText('add-status', '');
      page.wantUsed(0);
      page.type('add-name', 'Home phone');
      page.type('add-input', hex1);
      await page.click('add');
      page.wantText('add-status', errorText('saved', id1, undefined, 'Home phone'));
      page.wantRows([['Home phone', id1]]);
      page.wantStored(item1, hex1);
      page.wantStored(NAMES_ITEM, names([id1, 'Home phone']));
      page.wantUsed(2);
    },
  },
  {
    name: 'keys: an erase that is answered "done" but erased nothing → not erased',
    m: null, key: null, mode: 'eraseIgnored', expect: { screen: 'keys' }, erases: true,
    items: { [item1]: hex1, [NAMES_ITEM]: names([id1, 'Home phone']) },
    async steps(page) {
      await page.click('erase');
      await page.click('erase-yes');
      page.want('keys');
      page.wantText('erase-status', errorText('eraseFailed'));
      page.wantRows([['Home phone', id1]]);
      page.wantStored(item1, hex1);
      page.wantCalls(['get names', 'clear', 'get names']);
    },
  },
  {
    name: 'message → Key → Erase all keys → Back to message asks for the key again',
    m: v1.payload, key: v1.key, mode: 'present', expect: { screen: 'entry', code: 'keyMismatch', text: errorText('keyMismatch', id1) }, erases: true,
    async steps(page) {
      page.want('message');
      await page.click('key-button');
      page.want('keys');
      // An open confirmation doesn't outlive its screen.
      await page.click('erase');
      page.wantVisible('erase-confirm', true);
      await page.click('back');
      page.want('message');
      await page.click('key-button');
      page.want('keys');
      page.wantVisible('erase-confirm', false);
      page.wantText('erase-text', '');
      page.wantStored(item1, hex1);

      await page.click('erase');
      await page.click('erase-yes');
      page.wantText('erase-status', errorText('erased'));
      page.wantStored(item1, undefined);
      await page.click('back');
      page.want('entry', 'keyMismatch');
      page.wantCalls([`get ${item1}`, 'get names', `get ${item1}`, 'get names', 'clear', 'get names', `get ${item1}`]);
    },
  },
  {
    name: 'keys: storage failed → stops',
    m: null, key: null, mode: 'failed', expect: { screen: 'error', code: 'storageFailed', text: errorText('storageFailed') },
    async steps(page) {
      page.want('error', 'storageFailed');
      await page.click('key-button');
      page.want('error', 'storageFailed');
    },
  },
  {
    name: 'message → Key → Back to message',
    m: v1.payload, key: v1.key, mode: 'present', expect: opened,
    async steps(page) {
      page.want('message');
      await page.click('key-button');
      page.want('keys');
      page.wantText('msg-text', '');
      page.wantRows([]);
      await page.click('back');
      page.want('message');
      // Opening a message is one storage call: the list is read only for the key screen.
      page.wantCalls([`get ${item1}`, 'get names', `get ${item1}`]);
    },
  },
  {
    name: 'Telegram 8.0: Key stays on "Update Telegram"',
    m: v1.payload, key: v1.key, mode: 'present', version: '8.0', expect: versionCase.expect,
    async steps(page) {
      await page.click('key-button');
      page.want('error', 'update');
    },
  },
];

const allCases = [...cases, ...modeCases, versionCase, ...flowCases];

for (const [i, c] of cases.entries()) {
  const option = document.createElement('option');
  option.value = String(i);
  option.textContent = c.name;
  $('case').append(option);
}

// ---- Telegram's side of SecureStorage --------------------------------------------------

let frame = null;
let store = new Map();
let restorable = new Map();
let removed = new Set();
let events = [];
let calls = []; // What the page asked for, as "get|save|remove|restore <item name>" or "clear".
let writes = []; // Every [item name, value] the page saved.
let mode = 'present';

/**
 * Fills the store for a storage mode; `name`/`hex` are the case's key, `items`
 * the case's own extra items and `gone` the names of items removed earlier. In
 * mode namesFail everything works except saving the names item; in mode
 * eraseIgnored a clear is answered "done" but erases nothing.
 */
function setUp(newMode, name, hex, items = {}, gone = []) {
  mode = newMode;
  store = new Map();
  restorable = new Map();
  removed = new Set();
  events = [];
  calls = [];
  writes = [];
  if (name) {
    if (mode === 'present' || mode === 'eraseIgnored') store.set(name, hex);
    if (mode === 'restorable' || mode === 'restoreDeclined') restorable.set(name, hex);
    if (mode === 'nullString') removed.add(name);
    if (mode === 'invalid') store.set(name, 'not-a-key');
  }
  if (mode === 'full') fillToLimit();
  for (const [item, value] of Object.entries(items)) store.set(item, value);
  for (const item of gone) removed.add(item);
}

/** A removed item keeps its place, as on Telegram for Android: both kinds count. */
const used = () => store.size + removed.size;
const held = (key) => store.has(key) || removed.has(key);

/** Ten items that aren't listed: the next new item is over Telegram's quota. */
function fillToLimit() {
  for (let i = 0; store.size < MAX_ITEMS; i += 1) store.set(`key_${String(i).padStart(8, '0')}`, 'f'.repeat(64));
}

function reply(eventType, eventData) {
  frame.contentWindow.postMessage(JSON.stringify({ eventType, eventData }), location.origin);
}

const CALL_NAMES = {
  web_app_secure_storage_get_key: 'get',
  web_app_secure_storage_save_key: 'save',
  web_app_secure_storage_restore_key: 'restore',
  web_app_secure_storage_clear: 'clear',
};

function noteEvent(type, data) {
  const key = data && data.key;
  events.push(type);
  const saving = type === 'web_app_secure_storage_save_key';
  const call = saving && data.value === null ? 'remove' : CALL_NAMES[type] ?? type;
  calls.push(key ? `${call} ${key}` : call);
  if (saving && data.value !== null) writes.push([key, data.value]);
  $('events').textContent += `${type}${key ? ` ${key}` : ''}\n`;
}

window.addEventListener('message', (event) => {
  if (!frame || event.source !== frame.contentWindow) return;
  let message;
  try {
    message = JSON.parse(event.data);
  } catch {
    return;
  }
  const { eventType, eventData } = message || {};
  if (typeof eventType !== 'string' || !eventType.startsWith('web_app_secure_storage_')) return;
  noteEvent(eventType, eventData);
  if (mode === 'silent') return;
  const req_id = eventData.req_id;
  const fail = (error) => reply('secure_storage_failed', { req_id, error });
  if (mode === 'failed') return fail('UNSUPPORTED');
  const key = eventData.key;
  if (mode === 'namesFail' && key === NAMES_ITEM && eventType === 'web_app_secure_storage_save_key') return fail('UNKNOWN_ERROR');
  switch (eventType) {
    case 'web_app_secure_storage_get_key': {
      const value = store.has(key) ? store.get(key) : removed.has(key) ? 'null' : null;
      return reply('secure_storage_key_received', { req_id, value, can_restore: value === null && restorable.has(key) });
    }
    case 'web_app_secure_storage_save_key':
      // A remove arrives as a save of null; Telegram for Android stores the text "null".
      if (!held(key) && used() >= MAX_ITEMS) return fail('QUOTA_EXCEEDED');
      if (eventData.value === null) {
        store.delete(key);
        removed.add(key);
      } else {
        store.set(key, eventData.value);
        removed.delete(key);
      }
      return reply('secure_storage_key_saved', { req_id });
    case 'web_app_secure_storage_restore_key':
      if (mode === 'restoreDeclined') return fail('RESTORE_CANCELLED');
      if (!restorable.has(key)) return fail('RESTORE_UNAVAILABLE');
      store.set(key, restorable.get(key));
      restorable.delete(key);
      return reply('secure_storage_key_restored', { req_id, value: store.get(key) });
    case 'web_app_secure_storage_clear':
      // Sent only by Erase all keys: leaks() flags it in every other case.
      if (mode !== 'eraseIgnored') {
        store.clear();
        removed.clear();
      }
      return reply('secure_storage_cleared', { req_id });
    default:
      return fail('UNKNOWN_METHOD');
  }
});

// ---- Loading a case ------------------------------------------------------------------

function load(c, options) {
  setUp(options.mode, c.key ? itemName(keyOf(c.key).id) : null, c.key ? keyOf(c.key).hex : null, c.items, c.removed);
  $('events').textContent = '';
  const params = [
    ...(c.m === null ? [] : [`m=${c.m}`]),
    `tgWebAppVersion=${options.version}`,
    'tgWebAppPlatform=web',
    `tgWebAppThemeParams=${encodeURIComponent(JSON.stringify(THEMES[options.theme]))}`,
  ];
  if (frame) frame.remove();
  frame = document.createElement('iframe');
  frame.setAttribute('allow', 'clipboard-write');
  frame.title = 'Mini App';
  frame.src = `../index.html#${params.join('&')}`;
  const violations = [];
  frame.addEventListener('load', () => {
    frame.contentDocument.addEventListener('securitypolicyviolation', (e) => violations.push(e.violatedDirective));
    // Telegram's script prefers theme params saved by an earlier load in this tab
    // over the launch ones, so push the chosen theme the way Telegram does.
    reply('theme_changed', { theme_params: THEMES[options.theme] });
  });
  $('frame-slot').append(frame);
  return { frame, violations };
}

/** Waits until the page shows a screen other than loading and no flow is running. */
async function settle(loaded, timeoutMs = 9000) {
  const start = performance.now();
  for (;;) {
    const body = loaded.frame.contentDocument && loaded.frame.contentDocument.body;
    const screen = body && body.dataset.screen;
    if (screen && screen !== 'loading' && body.dataset.busy !== 'true') return screen;
    if (performance.now() - start > timeoutMs) return 'none';
    await new Promise((r) => setTimeout(r, 50));
  }
}

/** The owner's hands and eyes, for flow cases. Problems collect in `problems`. */
function pageDriver(loaded, problems) {
  const doc = () => loaded.frame.contentDocument;
  const node = (id) => doc().getElementById(id);
  const win = () => loaded.frame.contentWindow;
  return {
    want(screen, code) {
      const body = doc().body;
      if (body.dataset.screen !== screen) problems.push(`screen ${body.dataset.screen}, want ${screen}`);
      if (code !== undefined && body.dataset.error !== code) problems.push(`code ${body.dataset.error}, want ${code}`);
    },
    wantText(id, text) {
      if (node(id).textContent !== text) problems.push(`${id} text differs`);
    },
    wantEmpty(id) {
      if (node(id).value !== '') problems.push(`${id} not cleared`);
    },
    wantValue(id, value) {
      if (node(id).value !== value) problems.push(`${id} value differs`);
    },
    wantFocus(id) {
      if (doc().activeElement !== node(id)) problems.push(`${id} not focused`);
    },
    /** The rows of the key list, as [name, keyId] in order. */
    wantRows(rows) {
      const shown = [...doc().querySelectorAll('#key-list > li')].map((row) => [
        row.querySelector('.key-name').textContent,
        row.querySelector('.key-id').textContent,
        row.querySelector('button[data-key-id]').dataset.keyId,
        row.querySelector('button[data-key-id]').textContent,
      ]);
      const wanted = rows.map(([name, keyId]) => [name, `ID ${keyId}`, keyId, 'Forget…']);
      if (JSON.stringify(shown) !== JSON.stringify(wanted)) problems.push(`key list shows ${shown.length} rows, want ${wanted.length}, or they differ`);
    },
    /** Where the Forget confirmation sits: under the row of `keyId`, or (null) in its own place. */
    wantConfirmUnder(keyId) {
      const row = node('forget-confirm').closest('#key-list > li');
      const under = row ? row.querySelector('button[data-key-id]').dataset.keyId : null;
      if (under !== keyId) problems.push(`confirmation under ${under}, want ${keyId}`);
    },
    wantVisible(id, visible) {
      if (node(id).hidden === visible) problems.push(`${id} ${visible ? 'hidden' : 'shown'}`);
    },
    wantStored(name, value) {
      if (store.get(name) !== value) problems.push(`store ${name} ${value === undefined ? 'still set' : 'differs'}`);
    },
    /** How many places of the storage are in use, forgotten items included. */
    wantUsed(count) {
      if (used() !== count) problems.push(`${used()} places in use, want ${count}`);
    },
    /** Every storage call so far, in order, as "get|save|remove|restore <item name>" or "clear". */
    wantCalls(list) {
      if (calls.join() !== list.join()) problems.push(`calls ${calls.join(', ')}`);
    },
    type(id, value) {
      node(id).value = value;
      const { Event } = win();
      node(id).dispatchEvent(new Event('input', { bubbles: true }));
    },
    async click(id) {
      node(id).click();
      await settle(loaded);
    },
    /** Forget… on the row of `keyId`. */
    async clickRow(keyId) {
      const button = doc().querySelector(`#key-list button[data-key-id="${keyId}"]`);
      if (!button) return void problems.push(`no row for ${keyId}`);
      button.click();
      await settle(loaded);
      return undefined;
    },
    async enter(id) {
      const { KeyboardEvent } = win();
      node(id).dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }));
      await settle(loaded);
    },
  };
}

/**
 * Key hex or plaintext where it must not be: the DOM, any input, browser
 * storage, the names item. And storage used in a way the page never should:
 * an item that is neither key_<8 hex> nor the names item, the names item
 * removed, or the storage cleared by anything but Erase all keys (`mayErase`).
 */
function leaks(loaded, screen, mayErase = false) {
  const found = [];
  const doc = loaded.frame.contentDocument;
  const html = doc.documentElement.outerHTML;
  if (SECRETS.some((s) => html.includes(s)) || hasKeyStart(html)) found.push('key hex in the DOM');
  if (screen !== 'message' && PLAINTEXTS.some((p) => html.includes(p))) found.push('plaintext in the DOM');
  for (const input of doc.querySelectorAll('input')) {
    if (input.type === 'password' && input.value !== '') found.push(`${input.id} not empty`);
    if (hasKeyStart(input.value)) found.push(`key hex left in ${input.id}`);
  }
  for (const call of calls) {
    const [what, item] = call.split(' ');
    if (item !== undefined && item !== NAMES_ITEM && !/^key_[0-9a-f]{8}$/.test(item)) found.push(`storage item ${item}`);
    if (what === 'remove' && item === NAMES_ITEM) found.push('names item removed');
  }
  for (const [item, value] of writes) {
    if (item === NAMES_ITEM && hasKeyStart(value)) found.push('key hex in the names item');
  }
  const win = loaded.frame.contentWindow;
  for (const [label, area] of [['session storage', win.sessionStorage], ['local storage', win.localStorage]]) {
    for (let i = 0; i < area.length; i += 1) {
      const entry = `${area.key(i)}=${area.getItem(area.key(i))}`;
      if (SECRETS.some((s) => entry.includes(s)) || PLAINTEXTS.some((p) => entry.includes(p))) found.push(`secret in ${label}`);
    }
  }
  if (!mayErase && events.includes('web_app_secure_storage_clear')) found.push('storage cleared');
  return found;
}

function check(c, loaded, screen) {
  const doc = loaded.frame.contentDocument;
  const problems = [];
  const expect = c.expect;
  if (screen !== expect.screen) problems.push(`screen ${screen}, want ${expect.screen}`);
  if (expect.code && doc.body.dataset.error !== expect.code) problems.push(`code ${doc.body.dataset.error}, want ${expect.code}`);
  if (expect.screen === 'message') {
    if (doc.getElementById('msg-text').textContent !== expect.text) problems.push('text differs');
    if (doc.getElementById('msg-meta').textContent !== expect.meta) problems.push('part/key line differs');
  } else {
    if (doc.getElementById('msg-text').textContent !== '') problems.push('message text left in the DOM');
    if (expect.screen === 'error') {
      if (expect.text && doc.getElementById('error-text').textContent !== expect.text) problems.push('error text differs');
      if (doc.getElementById('enter-key').hidden === !!expect.enterKey) problems.push('Enter key button');
    }
    if (expect.screen === 'entry' && expect.text && doc.getElementById('entry-note').textContent !== expect.text) problems.push('entry note differs');
  }
  problems.push(...leaks(loaded, screen, c.erases === true));
  const extra = loaded.frame.contentWindow.performance
    .getEntriesByType('resource')
    .map((e) => new URL(e.name).pathname)
    .filter((p) => !ALLOWED_RESOURCES.has(p));
  if (extra.length) problems.push(`unexpected requests: ${extra.join(', ')}`);
  if (loaded.violations.length) problems.push(`CSP: ${loaded.violations.join(', ')}`);
  return problems;
}

async function runCase(c, o) {
  const loaded = load(c, o);
  let screen = await settle(loaded);
  const problems = [];
  if (c.steps) {
    try {
      await c.steps(pageDriver(loaded, problems));
    } catch (e) {
      problems.push(`step threw ${e && e.name}`);
    }
    screen = await settle(loaded);
  }
  problems.push(...check(c, loaded, screen));
  return problems;
}

function addResult(c, options, problems) {
  const row = document.createElement('tr');
  for (const [text, cls] of [[c.name], [options.mode], [problems.length ? 'FAIL' : 'PASS', problems.length ? 'fail' : 'pass'], [problems.join('; ')]]) {
    const td = document.createElement('td');
    td.textContent = text;
    if (cls) td.className = cls;
    row.append(td);
  }
  $('results').append(row);
}

const options = (c) => ({ mode: c.mode ?? $('mode').value, version: c.version ?? $('version').value, theme: $('theme').value });

$('load').addEventListener('click', async () => {
  const c = cases[Number($('case').value)];
  const o = { mode: $('mode').value, version: $('version').value, theme: $('theme').value };
  const loaded = load(c, o);
  $('status').textContent = `Loaded ${c.name}`;
  const screen = await settle(loaded);
  const problems = o.mode === 'present' && o.version === '9.1' ? check(c, loaded, screen) : [`screen ${screen} (no expectation for this storage/version)`];
  addResult(c, o, problems);
});

$('run-all').addEventListener('click', async () => {
  $('results').textContent = '';
  let passed = 0;
  for (const c of allCases) {
    const o = { ...options(c), mode: c.mode ?? 'present', version: c.version ?? '9.1' };
    $('status').textContent = `Running ${c.name}…`;
    const problems = await runCase(c, o);
    if (!problems.length) passed += 1;
    addResult(c, o, problems);
  }
  $('summary').textContent = `${passed} / ${allCases.length} passed`;
  $('summary').className = passed === allCases.length ? 'pass' : 'fail';
  $('status').textContent = 'Done';
});
