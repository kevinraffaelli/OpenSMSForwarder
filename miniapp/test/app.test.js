// Mini App page logic and static checks (Specification §1, §13.1–§13.5).
// Run: node --test miniapp/test/*.test.js
// Nothing here prints keys or plaintext.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';

import {
  MAX_ITEMS,
  MAX_KEYS,
  MAX_NAME_LENGTH,
  MIN_VERSION,
  NAMES_ITEM,
  QUOTA_EXCEEDED,
  STORAGE_TIMEOUT_MS,
  TEXTS,
  StorageError,
  addKey,
  chooseStart,
  defaultName,
  encodeNames,
  enterKey,
  eraseKeys,
  errorText,
  findStoredKey,
  forgetKey,
  isMissingValue,
  itemName,
  listKeys,
  lookupKey,
  messageMeta,
  normalizeKeyId,
  normalizeName,
  openPayload,
  parseNames,
  readM,
  readNames,
  removeName,
  secureClear,
  secureGet,
  secureRemove,
  secureRestore,
  secureSet,
  upsertName,
  writeNames,
} from '../app.js';
import { ERROR_CODES, ERROR_MESSAGES, decodePayload } from '../crypto.js';

const read = (path) => readFileSync(new URL(path, import.meta.url), 'utf8');
const vectors = JSON.parse(read('../../testvectors/crypto-v1.json'));
const spec = read('../../Specification.md');
const html = read('../index.html');
const sources = {
  'app.js': read('../app.js'),
  'crypto.js': read('../crypto.js'),
  'quiet.js': read('../quiet.js'),
};

const keyOf = (name) => vectors.keys[name];
const P = vectors.valid[0].payload;

/**
 * A fake SecureStorage that answers the way Telegram for Android does
 * (Specification §11, §13.3): at most MAX_ITEMS items, QUOTA_EXCEEDED for a new
 * item beyond that (overwriting is fine), and a removed item that reads back as
 * the string "null" and keeps its place: that client stores the text "null" in
 * the item, so only clear frees it. `store` holds the live items, `removed` the
 * removed ones that still hold a place, and `used` counts both. An item never
 * stored reads back as null here (Telegram for Android answers "", which the
 * page treats the same).
 *
 * `options` is a mode string for every method or
 * {mode, restorable: {name: value}, restore, removed: [names], frees}: `mode`
 * is a string, a {getItem: …} object or a function (method, item name) → mode,
 * so one item can fail alone; modes are 'answer' (default), 'fail', 'throw' and
 * 'silent', and for clear also 'ignored' (nothing is erased, yet the answer
 * says done, as Telegram for Android answers a clear that failed); restore is
 * 'accept' (default), 'decline', 'silent' or 'throw'. A missing item in
 * `restorable` reads back with canRestore. `removed` names items removed
 * earlier. `frees: true` makes it a client that really deletes a removed item.
 * `log` records method and item name only; `sets` records every
 * [item name, value] passed to setItem, for the canaries.
 */
function fakeStorage(items = {}, options = {}) {
  const opts = typeof options === 'string' ? { mode: options } : options;
  const store = new Map(Object.entries(items));
  const restorable = { ...(opts.restorable ?? {}) };
  const removed = new Set(opts.removed ?? []);
  const frees = opts.frees === true;
  const held = (key) => store.has(key) || removed.has(key);
  const used = () => store.size + removed.size;
  const log = [];
  const sets = [];
  const modeOf = (method, key) => {
    if (typeof opts.mode === 'function') return opts.mode(method, key) ?? 'answer';
    return typeof opts.mode === 'string' ? opts.mode : opts.mode?.[method] ?? 'answer';
  };
  const later = (fn) => queueMicrotask(fn);
  const self = {
    log,
    sets,
    store,
    removed,
    get used() {
      return used();
    },
    get asked() {
      return log.filter((e) => e.startsWith('getItem ')).map((e) => e.slice('getItem '.length));
    },
    getItem(key, callback) {
      log.push(`getItem ${key}`);
      const mode = modeOf('getItem', key);
      if (mode === 'throw') throw new Error('WebAppMethodUnsupported');
      if (mode === 'silent') return self;
      if (mode === 'fail') return void later(() => callback('UNSUPPORTED', null, null));
      const value = store.has(key) ? store.get(key) : removed.has(key) ? 'null' : null;
      const canRestore = isMissingValue(value) && Object.hasOwn(restorable, key) ? true : null;
      later(() => callback(null, value, canRestore));
      return self;
    },
    setItem(key, value, callback) {
      log.push(`setItem ${key}`);
      sets.push([key, value]);
      const mode = modeOf('setItem', key);
      if (mode === 'throw') throw new Error('WebAppMethodUnsupported');
      if (mode === 'silent') return self;
      if (mode === 'fail') return void later(() => callback('UNKNOWN_ERROR', null));
      if (!held(key) && used() >= MAX_ITEMS) return void later(() => callback(QUOTA_EXCEEDED, null));
      store.set(key, value);
      removed.delete(key);
      later(() => callback(null, true));
      return self;
    },
    removeItem(key, callback) {
      log.push(`removeItem ${key}`);
      const mode = modeOf('removeItem', key);
      if (mode === 'throw') throw new Error('WebAppMethodUnsupported');
      if (mode === 'silent') return self;
      if (mode === 'fail') return void later(() => callback('UNKNOWN_ERROR', null));
      if (frees) {
        store.delete(key);
      } else {
        // Telegram for Android saves the text "null" in the item: it needs a place like any other.
        if (!held(key) && used() >= MAX_ITEMS) return void later(() => callback(QUOTA_EXCEEDED, null));
        store.delete(key);
        removed.add(key);
      }
      later(() => callback(null, true));
      return self;
    },
    clear(callback) {
      log.push('clear');
      const mode = modeOf('clear');
      if (mode === 'throw') throw new Error('WebAppMethodUnsupported');
      if (mode === 'silent') return self;
      if (mode === 'fail') return void later(() => callback('UNKNOWN_ERROR', null));
      if (mode !== 'ignored') {
        store.clear();
        removed.clear();
      }
      later(() => callback(null, true));
      return self;
    },
    restoreItem(key, callback) {
      log.push(`restoreItem ${key}`);
      const outcome = opts.restore ?? 'accept';
      if (outcome === 'throw') throw new Error('WebAppMethodUnsupported');
      if (outcome === 'silent') return self;
      if (outcome === 'decline') return void later(() => callback('RESTORE_CANCELLED', null));
      if (!Object.hasOwn(restorable, key)) return void later(() => callback('RESTORE_UNAVAILABLE', null));
      const value = restorable[key];
      delete restorable[key];
      store.set(key, value);
      later(() => callback(null, value));
      return self;
    },
  };
  return self;
}
const storageWith = (name, value = keyOf(name).hex) => fakeStorage({ [`key_${keyOf(name).id}`]: value });
/** Ten other items (keys that aren't listed), so the next new item is over the quota. */
const fullItems = () => Object.fromEntries(Array.from({ length: MAX_ITEMS }, (_, i) => [`key_${String(i).padStart(8, '0')}`, keyOf('k0').hex]));

/** No result ever carries key hex, and only a message result carries plaintext. */
const SECRETS = Object.values(vectors.keys).map((k) => k.hex);
const PLAINTEXTS = vectors.valid.map((v) => v.plaintext).filter((p) => p.length >= 8);
function assertNoSecrets(result) {
  const json = JSON.stringify(result);
  for (const hex of SECRETS) {
    assert.ok(!json.includes(hex) && !json.includes(hex.toUpperCase()), 'key hex in a result');
  }
  if (result.screen !== 'message') {
    for (const p of PLAINTEXTS) assert.ok(!json.includes(p), 'plaintext in a non-message result');
  }
  return result;
}
/**
 * What a flow may do to storage (Specification §13.3, docs/DECISIONS.md D8, D11): it
 * names only key_<8 hex> items and the names item, never removes the names
 * item, writes that item in its strict form, with no key hex in it, and never
 * empties the storage unless it is Erase all keys (`erased`).
 */
function assertWrites(storage, { erased = false } = {}) {
  for (const entry of storage.log) {
    if (entry === 'clear') {
      assert.ok(erased, 'only Erase all keys empties the storage');
      continue;
    }
    const [method, name] = entry.split(' ');
    assert.match(name, method === 'removeItem' ? /^key_[0-9a-f]{8}$/ : /^(key_[0-9a-f]{8}|names)$/, entry);
  }
  for (const [name, value] of storage.sets) {
    if (name !== NAMES_ITEM) {
      assert.match(value, /^[0-9a-f]{64}$/, 'a key is stored as 64 lowercase hex digits');
      continue;
    }
    for (const hex of SECRETS) assert.ok(!value.toLowerCase().includes(hex), 'key hex in the names item');
    assert.equal(encodeNames(parseNames(value)), value, 'the names item is written in its strict form');
  }
  return storage;
}
/** The stored names item, and the value a list of [keyId, name] pairs is stored as. */
const namesOf = (storage) => storage.store.get(NAMES_ITEM);
const pairs = (...list) => JSON.stringify(list);
/** Only the names item fails, in `how`, while `on()` says so. */
const namesFail = (method, how = 'fail', on = () => true) => (m, key) => (on() && m === method && key === NAMES_ITEM ? how : 'answer');

// ---- readM (Specification §13.2) -------------------------------------------------

test('readM: m first, last, alone', () => {
  assert.equal(readM(`#m=${P}&tgWebAppVersion=9.1&tgWebAppPlatform=android`), P);
  assert.equal(readM(`#tgWebAppVersion=9.1&tgWebAppPlatform=android&m=${P}`), P);
  assert.equal(readM(`#m=${P}`), P);
  assert.equal(readM(`m=${P}`), P);
});

test('readM: missing m is null, empty m is ""', () => {
  for (const h of ['', '#', '#tgWebAppVersion=9.1', '#m', '#mm=abc', '#xm=abc&am=1', undefined, null, 7]) {
    assert.equal(readM(h), null, String(h));
  }
  assert.equal(readM('#m='), '');
  assert.equal(readM('#m=&tgWebAppVersion=9.1'), '');
});

test('readM: the value is taken raw', () => {
  assert.equal(readM('#m=ab+cd&x=1'), 'ab+cd');
  assert.equal(readM('#m=ab%2Bcd'), 'ab%2Bcd');
  assert.equal(readM('#m=ab%20cd'), 'ab%20cd');
  assert.equal(readM('#m=a=b'), 'a=b');
});

test('readM: = inside other parameters and extra Telegram parameters', () => {
  const theme = encodeURIComponent(JSON.stringify({ bg_color: '#ffffff', text_color: '#000000' }));
  const hash = `#m=${P}&tgWebAppData=query_id%3DAA%26user%3D1&tgWebAppVersion=9.1&tgWebAppThemeParams=${theme}&weird=a=b=c`;
  assert.equal(readM(hash), P);
  assert.equal(readM('#weird=m=zzz&m=real'), 'real');
});

test('readM: the first of two m wins', () => {
  assert.equal(readM('#m=first&m=second'), 'first');
});

// ---- Small helpers ---------------------------------------------------------------

test('isMissingValue: null, undefined, "" and the string "null"', () => {
  for (const v of [null, undefined, '', 'null']) assert.equal(isMissingValue(v), true, String(v));
  for (const v of [keyOf('k1').hex, 'NULL', ' null', '0', 'x']) assert.equal(isMissingValue(v), false, v);
});

test('chooseStart', () => {
  assert.equal(chooseStart({ versionOk: false, m: P }), 'update');
  assert.equal(chooseStart({ versionOk: false, m: null }), 'update');
  assert.equal(chooseStart({ versionOk: true, m: null }), 'keys');
  assert.equal(chooseStart({ versionOk: true, m: '' }), 'open');
  assert.equal(chooseStart({ versionOk: true, m: P }), 'open');
  assert.equal(MIN_VERSION, '9.0');
});

test('errorText: every code, with the key ID filled in', () => {
  for (const code of ERROR_CODES) {
    const text = errorText(code, '0a1b2c3d');
    assert.equal(text, ERROR_MESSAGES[code].replace('{keyId}', '0a1b2c3d'));
    assert.doesNotMatch(text, /\{keyId\}/);
  }
  assert.equal(errorText('keyMismatch', '630dcd29'), 'No key for ID 630dcd29 on this phone');
  assert.equal(errorText('badBase64'), 'This message link is incomplete');
  assert.equal(errorText('update'), 'Update Telegram to read encrypted SMSs');
  assert.equal(errorText('invalidStoredKey', '630dcd29'), 'The stored key for ID 630dcd29 is invalid');
  assert.equal(errorText('wrongKeyId', '630dcd29', '66687aad'), 'That key has ID 66687aad; this message needs 630dcd29');
  assert.equal(
    errorText('storageFull'),
    "This phone's key storage is full. Forgetting a key may not free its place: use Erase all keys on the Key screen, then add the keys you need again.",
  );
  assert.equal(errorText('confirmErase'), 'Erase all keys and names on this phone? No message can be opened here until its key is entered again.');
  assert.equal(errorText('erased'), 'Erased all keys on this phone');
  assert.equal(errorText('eraseFailed'), "The keys couldn't be erased: they are still stored on this phone");
  assert.equal(errorText('saved', '630dcd29', undefined, 'Home phone'), 'Saved "Home phone" (ID 630dcd29)');
  assert.equal(errorText('forgottenNamed', '630dcd29', undefined, 'Key 1'), 'Forgot "Key 1" (ID 630dcd29)');
  assert.equal(errorText('savedUnlisted', '630dcd29'), "Saved, but it couldn't be added to the list (ID 630dcd29)");
  assert.equal(
    errorText('confirmForgetNamed', '630dcd29', undefined, 'Home phone'),
    'Forget "Home phone" (ID 630dcd29)? Messages that need it can\'t be opened until it is entered again.',
  );
  // The name goes in last and as it is: no template field or replacement pattern in it is expanded.
  assert.equal(errorText('saved', '630dcd29', undefined, '{keyId} $& {name}'), 'Saved "{keyId} $& {name}" (ID 630dcd29)');
  assert.equal(errorText('duplicateName', undefined, undefined, 'Home'), 'Another key is already called "Home"');
  assert.equal(errorText('enterKeyFor', '630dcd29'), 'Enter the key for ID 630dcd29');
  for (const code of Object.keys(TEXTS)) assert.doesNotMatch(errorText(code, 'abcdef01', '01234567', 'Home'), /\{\w+\}/);
  assert.equal(errorText('noSuchKey', '$&$1'), 'No key with ID $&$1 is stored on this phone', 'no replacement patterns');
  assert.throws(() => errorText('nope'));
  assert.throws(() => errorText('toString'));
});

test('messageMeta', () => {
  assert.equal(messageMeta({ part: 1, parts: 1, keyId: '630dcd29' }), 'Key ID 630dcd29');
  assert.equal(messageMeta({ part: 2, parts: 3, keyId: '66687aad' }), 'Part 2 of 3 · Key ID 66687aad');
});

// ---- SecureStorage adapter (Specification §13.3) ------------------------------------

const code = (e) => e instanceof StorageError && e.code;

test('secureGet: value, canRestore, failure, throw, timeout', async () => {
  assert.deepEqual(await secureGet(fakeStorage({ a: 'v' }), 'a'), { value: 'v', canRestore: false });
  assert.deepEqual(await secureGet(fakeStorage({}, { restorable: { a: 'v' } }), 'a'), { value: null, canRestore: true });
  await assert.rejects(secureGet(fakeStorage({}, 'fail'), 'a'), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureGet(fakeStorage({}, 'throw'), 'a'), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureGet(undefined, 'a'), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureGet(fakeStorage({}, 'silent'), 'a', 20), (e) => code(e) === 'storageTimeout');
  assert.equal(STORAGE_TIMEOUT_MS, 5000);
});

test('secureGet: a synchronous answer and a late second answer', async () => {
  let cb;
  const storage = { getItem: (k, c) => { cb = c; c(null, 'first', null); } };
  assert.deepEqual(await secureGet(storage, 'a'), { value: 'first', canRestore: false });
  cb('late error'); // ignored: already settled
});

test('secureSet: saved, full, failed, throw, timeout', async () => {
  const storage = fakeStorage();
  assert.equal(await secureSet(storage, 'key_00000001', 'v'), undefined);
  assert.equal(storage.store.get('key_00000001'), 'v');
  await assert.rejects(secureSet(fakeStorage(fullItems()), 'key_0a0b0c0d', 'v'), (e) => code(e) === 'storageFull');
  await assert.rejects(secureSet(fakeStorage({}, 'fail'), 'a', 'v'), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureSet(fakeStorage({}, 'throw'), 'a', 'v'), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureSet({ setItem: (k, v, c) => c(null, false) }, 'a', 'v'), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureSet({ setItem: (k, v, c) => c('quota_exceeded') }, 'a', 'v'), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureSet(fakeStorage({}, 'silent'), 'a', 'v', 20), (e) => code(e) === 'storageTimeout');
  assert.equal(QUOTA_EXCEEDED, 'QUOTA_EXCEEDED');
  assert.equal(MAX_ITEMS, 10);
  assert.equal(MAX_KEYS, 9, '9 keys and the names item');
  assert.equal(NAMES_ITEM, 'names');
});

test('secureSet: overwriting an item is not over the quota', async () => {
  const items = fullItems();
  const storage = fakeStorage(items);
  await secureSet(storage, Object.keys(items)[3], 'w');
  assert.equal(storage.store.size, MAX_ITEMS);
});

test('secureRemove: removed, failed, throw, timeout', async () => {
  const storage = fakeStorage({ a: 'v' });
  await secureRemove(storage, 'a');
  assert.deepEqual(await secureGet(storage, 'a'), { value: 'null', canRestore: false }, 'Android reads back "null"');
  await assert.rejects(secureRemove(fakeStorage({}, 'fail'), 'a'), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureRemove(fakeStorage({}, 'throw'), 'a'), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureRemove(fakeStorage({}, 'silent'), 'a', 20), (e) => code(e) === 'storageTimeout');
});

test('secureRemove: on Telegram for Android the removed item keeps its place', async () => {
  const items = fullItems();
  const first = Object.keys(items)[0];
  const storage = fakeStorage(items);
  await secureRemove(storage, first);
  assert.equal(storage.store.has(first), false);
  assert.equal(storage.used, MAX_ITEMS, 'still 10 places in use');
  await assert.rejects(secureSet(storage, 'key_0a0b0c0d', 'v'), (e) => code(e) === 'storageFull');
  // The removed item itself can be written again.
  await secureSet(storage, first, 'w');
  assert.equal(storage.used, MAX_ITEMS);
  // A client that really deletes a removed item frees its place.
  const freeing = fakeStorage(items, { frees: true });
  await secureRemove(freeing, first);
  await secureSet(freeing, 'key_0a0b0c0d', 'v');
  assert.equal(freeing.used, MAX_ITEMS);
});

test('secureClear: emptied, failed, throw, timeout', async () => {
  const storage = fakeStorage({ a: 'v', b: 'w' }, { removed: ['c'] });
  assert.equal(storage.used, 3);
  assert.equal(await secureClear(storage), undefined);
  assert.equal(storage.used, 0, 'the places of removed items are free again');
  assert.deepEqual(await secureGet(storage, 'a'), { value: null, canRestore: false });
  assert.deepEqual(storage.log, ['clear', 'getItem a']);
  await assert.rejects(secureClear(fakeStorage({}, 'fail')), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureClear(fakeStorage({}, 'throw')), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureClear({ clear: (c) => c(null, false) }), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureClear(undefined), (e) => code(e) === 'storageFailed');
  await assert.rejects(secureClear(fakeStorage({}, 'silent'), 20), (e) => code(e) === 'storageTimeout');
});

test('secureRestore: value, declined, unavailable, throw', async () => {
  assert.equal(await secureRestore(fakeStorage({}, { restorable: { a: 'v' } }), 'a'), 'v');
  assert.equal(await secureRestore(fakeStorage({}, { restorable: { a: 'v' }, restore: 'decline' }), 'a'), null);
  assert.equal(await secureRestore(fakeStorage(), 'a'), null);
  assert.equal(await secureRestore(fakeStorage({}, { restore: 'throw' }), 'a'), null);
  assert.equal(await secureRestore(undefined, 'a'), null);
});

test('secureRestore: no timeout, it waits for the owner', () => {
  const real = globalThis.setTimeout;
  let armed = 0;
  globalThis.setTimeout = (...args) => {
    armed += 1;
    return real(...args);
  };
  try {
    secureRestore(fakeStorage({}, { restorable: { a: 'v' }, restore: 'silent' }), 'a');
    assert.equal(armed, 0, 'restoreItem arms no timer');
    secureGet(fakeStorage({ a: 'v' }), 'a');
    assert.equal(armed, 1, 'getItem does');
  } finally {
    globalThis.setTimeout = real;
  }
});

// ---- openPayload (Specification §13.2–§13.4) -----------------------------------------

test('openPayload: valid vectors show their text, part and key ID', async (t) => {
  for (const v of vectors.valid) {
    await t.test(v.name, async () => {
      const storage = storageWith(v.key);
      const r = await openPayload(v.payload, storage);
      assert.equal(r.screen, 'message');
      assert.ok(r.text === v.plaintext, 'plaintext differs');
      assert.deepEqual([r.part, r.parts, r.keyId], [v.part, v.parts, keyOf(v.key).id]);
      assert.deepEqual(storage.log, [`getItem key_${keyOf(v.key).id}`]);
      assertNoSecrets(r);
    });
  }
});

test('openPayload: invalid vectors show their message', async (t) => {
  for (const v of vectors.invalid) {
    await t.test(v.name, async () => {
      let keyId;
      try {
        keyId = decodePayload(v.payload).keyId;
      } catch {
        keyId = undefined;
      }
      const r = assertNoSecrets(await openPayload(v.payload, storageWith(v.key)));
      assert.equal(r.code, v.error);
      assert.equal(r.text, ERROR_MESSAGES[v.error].replace('{keyId}', keyId ?? ''));
      if (v.error === 'keyMismatch') {
        // No key for the payload's ID on this phone: the entry screen.
        assert.equal(r.screen, 'entry');
        assert.deepEqual(Object.keys(r).sort(), ['code', 'keyId', 'screen', 'text']);
      } else {
        assert.equal(r.screen, 'error');
        assert.equal(r.enterKey, false);
        assert.deepEqual(Object.keys(r).sort(), ['code', 'enterKey', 'keyId', 'screen', 'text']);
      }
    });
  }
});

test('openPayload: missing m or empty m is "incomplete"', async () => {
  for (const m of [null, '', '%2B']) {
    const storage = fakeStorage();
    const r = await openPayload(m, storage);
    assert.deepEqual([r.screen, r.code, r.text], ['error', 'badBase64', 'This message link is incomplete']);
    assert.deepEqual(storage.log, []);
  }
});

const v1 = vectors.valid.find((v) => v.key === 'k1');
const id1 = keyOf('k1').id;
const id0 = keyOf('k0').id;
const name1 = itemName(id1);
const hex1 = keyOf('k1').hex;
const hex0 = keyOf('k0').hex;
/** How an owner might type or paste a key: upper case, grouped, with a dash and a newline. */
const typed1 = `${hex1.toUpperCase().replace(/(.{8})/g, '$1 ').slice(0, 30)}-${hex1.toUpperCase().replace(/(.{8})/g, '$1 ').slice(30)}\n`;

test('openPayload: a missing key goes to the entry screen (null, "", "null")', async () => {
  const removed = fakeStorage({ [name1]: hex1 });
  await secureRemove(removed, name1);
  for (const storage of [fakeStorage(), storageWith('k1', ''), storageWith('k1', 'null'), removed]) {
    const r = assertNoSecrets(await openPayload(v1.payload, storage));
    assert.deepEqual(r, { screen: 'entry', code: 'keyMismatch', text: `No key for ID ${id1} on this phone`, keyId: id1 });
    assert.ok(!storage.log.some((e) => e.startsWith('restoreItem')), 'no restore without canRestore');
  }
});

test('openPayload: canRestore → restoreItem → decrypted', async () => {
  const storage = fakeStorage({}, { restorable: { [name1]: hex1 } });
  const r = assertNoSecrets(await openPayload(v1.payload, storage));
  assert.equal(r.screen, 'message');
  assert.ok(r.text === v1.plaintext);
  assert.deepEqual(storage.log, [`getItem ${name1}`, `restoreItem ${name1}`]);
});

test('openPayload: canRestore with "null" or "" also restores', async () => {
  for (const value of ['null', '']) {
    const storage = fakeStorage({ [name1]: value }, { restorable: { [name1]: hex1 } });
    assert.equal((await openPayload(v1.payload, storage)).screen, 'message', JSON.stringify(value));
  }
});

test('openPayload: restore declined, unavailable, failing or empty → entry screen', async () => {
  const cases = [
    fakeStorage({}, { restorable: { [name1]: hex1 }, restore: 'decline' }),
    fakeStorage({}, { restorable: { [name1]: hex1 }, restore: 'throw' }),
    fakeStorage({}, { restorable: { [name1]: 'null' } }),
    fakeStorage({}, { restorable: { [name1]: '' } }),
    { getItem: (k, c) => c(null, null, true), restoreItem: (k, c) => c('RESTORE_UNAVAILABLE', null) },
  ];
  for (const storage of cases) {
    const r = assertNoSecrets(await openPayload(v1.payload, storage));
    assert.deepEqual([r.screen, r.code, r.keyId], ['entry', 'keyMismatch', id1]);
  }
});

test('openPayload: a restored value that is not the key → invalid stored key', async () => {
  for (const value of ['zz', hex0]) {
    const r = await openPayload(v1.payload, fakeStorage({}, { restorable: { [name1]: value } }));
    assert.deepEqual([r.screen, r.code, r.enterKey], ['error', 'invalidStoredKey', true]);
  }
});

test('openPayload: an invalid stored key', async () => {
  for (const value of ['zz', hex1.slice(1), 42, hex0]) {
    const r = assertNoSecrets(await openPayload(v1.payload, storageWith('k1', value)));
    assert.deepEqual([r.screen, r.code, r.enterKey], ['error', 'invalidStoredKey', true], String(value).slice(0, 4));
    assert.equal(r.text, `The stored key for ID ${id1} is invalid`);
  }
  // A typed-form key (upper case, spaces) still parses.
  assert.equal((await openPayload(v1.payload, storageWith('k1', typed1))).screen, 'message');
});

test('openPayload: storage failure, throw, unsupported and timeout', async () => {
  const failed = await openPayload(v1.payload, fakeStorage({}, 'fail'));
  assert.deepEqual([failed.screen, failed.code, failed.text], ['error', 'storageFailed', TEXTS.storageFailed]);
  assert.equal((await openPayload(v1.payload, fakeStorage({}, 'throw'))).code, 'storageFailed');
  assert.equal((await openPayload(v1.payload, undefined)).code, 'storageFailed');
  assert.equal((await openPayload(v1.payload, {})).code, 'storageFailed');
  const slow = await openPayload(v1.payload, fakeStorage({}, 'silent'), 20);
  assert.deepEqual([slow.code, slow.text], ['storageTimeout', TEXTS.storageTimeout]);
});

test('lookupKey: found, missing, invalid', async () => {
  const found = await lookupKey(storageWith('k1'), id1);
  assert.equal(found.status, 'found');
  assert.equal(found.key.extractable, false);
  assert.deepEqual(found.key.usages, ['decrypt']);
  assert.deepEqual(await lookupKey(fakeStorage(), id1), { status: 'missing' });
  assert.deepEqual(await lookupKey(storageWith('k1', hex0), id1), { status: 'invalid' });
  await assert.rejects(lookupKey(fakeStorage({}, 'fail'), id1), (e) => code(e) === 'storageFailed');
});

// ---- Key names (Specification §13.3, docs/DECISIONS.md D8) ----------------------------------------

const v0 = vectors.valid.find((v) => v.key === 'k0');
const name0 = itemName(id0);
/** Nine listed keys and the names item: the storage as full as the page ever fills it. */
const nineIds = Array.from({ length: MAX_KEYS }, (_, i) => `0000000${i}`);
const nineListed = (ids = nineIds) => ({
  ...Object.fromEntries(ids.map((id) => [itemName(id), id === id1 ? hex1 : hex0])),
  [NAMES_ITEM]: JSON.stringify(ids.map((id, i) => [id, `Key ${i + 1}`])),
});

test('normalizeName: trimmed; blank is ""; too long or a control character is refused', () => {
  assert.deepEqual(normalizeName('  Home phone \n'), { name: 'Home phone' });
  for (const blank of ['', '   ', '\n\t ', undefined, null]) assert.deepEqual(normalizeName(blank), { name: '' }, JSON.stringify(blank));
  assert.deepEqual(normalizeName('x'.repeat(MAX_NAME_LENGTH)), { name: 'x'.repeat(24) });
  assert.deepEqual(normalizeName('🔑'.repeat(24)), { name: '🔑'.repeat(24) }, 'counted in code points');
  assert.deepEqual(normalizeName('Móvil de Ana · 2'), { name: 'Móvil de Ana · 2' });
  const bad = ['x'.repeat(25), '🔑'.repeat(25), 'a\nb', 'a\tb', 'a\u0000b', 'a\u007fb', 'a\u0085b', 'a b', 'a b', 'a\ud800b', 42, {}, ['x']];
  for (const input of bad) assert.deepEqual(normalizeName(input), { error: 'badName' }, JSON.stringify(input));
  assert.equal(MAX_NAME_LENGTH, 24);
});

test('normalizeName: a name that looks like a key is refused', () => {
  const grouped = hex1.slice(0, 16).replace(/(.{4})/g, '$1 ');
  const keyLike = [hex1, hex1.toUpperCase(), typed1, hex1.slice(0, 24), hex1.slice(0, 16), grouped, `${hex1.slice(0, 8)}-${hex1.slice(8, 16)}`, '1234 5678 9012 3456'];
  for (const [i, input] of keyLike.entries()) assert.ok(normalizeName(input).error === 'nameIsKey', `key-like input ${i}`);
  const fine = [hex1.slice(0, 15), 'deadbeef', 'Key 1', 'Home 0123456789abcdef', 'Bank 2026-11-16'];
  for (const [i, input] of fine.entries()) assert.ok(normalizeName(input).name === input, `ordinary name ${i}`);
});

test('parseNames: the stored list, read strictly', () => {
  const good = `[["${id0}","Home phone"],["${id1}","Key 2"]]`;
  assert.deepEqual(parseNames(good), [{ keyId: id0, name: 'Home phone' }, { keyId: id1, name: 'Key 2' }]);
  assert.equal(encodeNames(parseNames(good)), good);
  assert.deepEqual(parseNames('[]'), []);
  assert.equal(encodeNames([]), '[]');
  const numbered = (n) => JSON.stringify(Array.from({ length: n }, (_, i) => [`0000000${i}`, `Key ${i + 1}`]));
  assert.equal(parseNames(numbered(MAX_KEYS)).length, MAX_KEYS);
  // Names survive the round trip as typed, quotes, backslashes and emoji included.
  const odd = [{ keyId: id0, name: 'a "b" \\ c' }, { keyId: id1, name: '🔑 Ana’s' }];
  assert.deepEqual(parseNames(encodeNames(odd)), odd);

  const malformed = [
    null, undefined, 42, '', 'null', 'not json', '{}', '"x"', '[[]]', '[null]', `[["${id0}"]]`, `[["${id0}","a","b"]]`,
    `[{"keyId":"${id0}","name":"a"}]`, `[["${id0.toUpperCase()}","a"]]`, '[["1234567","a"]]', '[["123456789","a"]]',
    '[[12345678,"a"]]', '[["key_1234","a"]]', `[["${id0}",""]]`, `[["${id0}"," a"]]`, `[["${id0}","a "]]`, `[["${id0}",7]]`,
    `[["${id0}",null]]`, `[["${id0}","${'x'.repeat(25)}"]]`, `[["${id0}","a\\nb"]]`, `[["${id0}","a\\u0000b"]]`,
    `[["${id0}","a"],["${id0}","b"]]`, `[["${id0}","a"],["${id1}","a"]]`, `[["${id0}","${hex1.slice(0, 16)}"]]`,
    `[["${id0}","a"],null]`, `[["${id0}","a"]`, numbered(MAX_KEYS + 1),
  ];
  for (const [i, value] of malformed.entries()) assert.deepEqual(parseNames(value), [], `malformed value ${i}`);
});

test('defaultName: "Key N" with the lowest number not in use', () => {
  const named = (...names) => names.map((name, i) => ({ keyId: `0000000${i}`, name }));
  assert.equal(defaultName([]), 'Key 1');
  assert.equal(defaultName(named('Home phone')), 'Key 1');
  assert.equal(defaultName(named('Key 1', 'Key 3')), 'Key 2');
  assert.equal(defaultName(named('Key 2', 'Key 1', 'Office')), 'Key 3');
  assert.equal(defaultName(named('key 1', 'Key  1')), 'Key 1', 'names are compared exactly');
});

test('upsertName: a new key goes last, a listed key keeps its place', () => {
  const list = [{ keyId: id0, name: 'Home phone' }, { keyId: id1, name: 'Key 1' }];
  const before = JSON.stringify(list);
  assert.deepEqual(upsertName([], id0, 'Home phone'), { list: [{ keyId: id0, name: 'Home phone' }], name: 'Home phone' });
  assert.deepEqual(upsertName([], id0, ''), { list: [{ keyId: id0, name: 'Key 1' }], name: 'Key 1' });
  assert.deepEqual(upsertName(list, '00000001', ''), { list: [...list, { keyId: '00000001', name: 'Key 2' }], name: 'Key 2' });
  // A listed key: blank keeps its name, a new name renames it in place, its own name is no duplicate.
  assert.deepEqual(upsertName(list, id0, ''), { list, name: 'Home phone' });
  assert.deepEqual(upsertName(list, id0, 'Office'), { list: [{ keyId: id0, name: 'Office' }, list[1]], name: 'Office' });
  assert.deepEqual(upsertName(list, id0, 'Home phone'), { list, name: 'Home phone' });
  // A name another key has.
  assert.deepEqual(upsertName(list, id0, 'Key 1'), { error: 'duplicateName' });
  assert.deepEqual(upsertName(list, '00000001', 'Home phone'), { error: 'duplicateName' });
  assert.equal(JSON.stringify(list), before, 'the list passed in is not changed');
});

test('upsertName: 9 listed keys are the limit for a new key, not for a listed one', () => {
  const nine = nineIds.map((keyId, i) => ({ keyId, name: `Key ${i + 1}` }));
  assert.deepEqual(upsertName(nine, id1, ''), { error: 'storageFull' });
  assert.deepEqual(upsertName(nine, id1, 'Tenth'), { error: 'storageFull' });
  assert.equal(upsertName(nine, '00000004', 'Renamed').list.length, MAX_KEYS);
  assert.equal(upsertName(nine.slice(1), id1, '').name, 'Key 1', 'the freed number is used again');
});

test('removeName', () => {
  const list = [{ keyId: id0, name: 'Home phone' }, { keyId: id1, name: 'Key 1' }];
  assert.deepEqual(removeName(list, id0), [list[1]]);
  assert.deepEqual(removeName(list, '00000001'), list);
  assert.deepEqual(removeName([], id0), []);
  assert.equal(list.length, 2);
});

test('readNames and writeNames: absent, stored, emptied, corrupt, restorable, failing', async () => {
  const list = [{ keyId: id0, name: 'Home phone' }, { keyId: id1, name: 'Key 1' }];
  const storage = fakeStorage();
  assert.deepEqual(await readNames(storage), []);
  await writeNames(storage, list);
  assert.equal(namesOf(storage), pairs([id0, 'Home phone'], [id1, 'Key 1']));
  assert.deepEqual(await readNames(storage), list);
  await writeNames(storage, []);
  assert.equal(namesOf(storage), '[]', 'an empty list is stored: the item is never removed');
  assertWrites(storage);
  for (const value of ['not json', 'null', '', '{"a":1}']) assert.deepEqual(await readNames(fakeStorage({ [NAMES_ITEM]: value })), [], value);

  const restorable = fakeStorage({}, { restorable: { [NAMES_ITEM]: pairs([id0, 'Home phone']) } });
  assert.deepEqual(await readNames(restorable), [list[0]]);
  assert.deepEqual(restorable.log, ['getItem names', 'restoreItem names']);
  const declined = fakeStorage({}, { restorable: { [NAMES_ITEM]: pairs([id0, 'Home phone']) }, restore: 'decline' });
  assert.deepEqual(await readNames(declined), []);

  await assert.rejects(readNames(fakeStorage({}, 'fail')), (e) => code(e) === 'storageFailed');
  await assert.rejects(readNames(fakeStorage({}, 'silent'), 20), (e) => code(e) === 'storageTimeout');
  await assert.rejects(writeNames(fakeStorage(fullItems()), list), (e) => code(e) === 'storageFull');
});

// ---- Entry screen (Specification §13.3) ---------------------------------------------------

test('enterKey: the right key is stored as key_<id> in lowercase hex, listed, and decrypts', async () => {
  for (const input of [hex1, typed1]) {
    const storage = fakeStorage();
    const r = assertNoSecrets(await enterKey(input, '', v1.payload, storage));
    assert.equal(r.screen, 'message');
    assert.ok(r.text === v1.plaintext);
    assert.deepEqual([r.part, r.parts, r.keyId, r.note], [v1.part, v1.parts, id1, undefined]);
    // The key is written before the list.
    assert.deepEqual(storage.log, ['getItem names', `setItem ${name1}`, 'setItem names']);
    assert.ok(storage.store.get(name1) === hex1, 'stored form');
    assert.equal(namesOf(storage), pairs([id1, 'Key 1']));
    assertWrites(storage);
    // And the next open finds it, with one storage call.
    storage.log.length = 0;
    assert.equal((await openPayload(v1.payload, storage)).screen, 'message');
    assert.deepEqual(storage.log, [`getItem ${name1}`]);
  }
});

test('enterKey: a typed name is listed; a listed key keeps its name when the field is left blank', async () => {
  const storage = fakeStorage({ [name0]: hex0, [NAMES_ITEM]: pairs([id0, 'Office']) });
  assert.equal((await enterKey(hex1, '  Home phone ', v1.payload, storage)).screen, 'message');
  assert.equal(namesOf(storage), pairs([id0, 'Office'], [id1, 'Home phone']));
  // An invalid stored value → Enter key → the key again, with no name typed.
  storage.store.set(name1, 'zz');
  assert.equal((await openPayload(v1.payload, storage)).code, 'invalidStoredKey');
  assert.equal((await enterKey(hex1, '', v1.payload, storage)).screen, 'message');
  assert.equal(namesOf(storage), pairs([id0, 'Office'], [id1, 'Home phone']));
  assert.equal((await enterKey(hex1, 'Mine', v1.payload, storage)).screen, 'message');
  assert.equal(namesOf(storage), pairs([id0, 'Office'], [id1, 'Mine']), 'a new name renames it');
  assertWrites(storage);
});

test('enterKey: a refused name stores nothing', async () => {
  const storage = fakeStorage({ [name0]: hex0, [NAMES_ITEM]: pairs([id0, 'Office']) });
  const dup = assertNoSecrets(await enterKey(hex1, 'Office', v1.payload, storage));
  assert.deepEqual(dup, { screen: 'entry', code: 'duplicateName', text: 'Another key is already called "Office"', keyId: id1 });
  assert.deepEqual(storage.log, ['getItem names']);
  // The name is checked before the key, so a key typed as the name is refused whatever the key field holds.
  for (const [name, want] of [['x'.repeat(25), 'badName'], ['a\nb', 'badName'], [hex1, 'nameIsKey'], [hex0.slice(0, 24), 'nameIsKey']]) {
    const fresh = fakeStorage();
    for (const key of [hex1, '', hex0]) {
      const r = assertNoSecrets(await enterKey(key, name, v1.payload, fresh));
      assert.deepEqual([r.screen, r.code, r.text, r.keyId], ['entry', want, TEXTS[want], id1]);
    }
    assert.deepEqual(fresh.log, []);
  }
});

test('enterKey: a key with another ID is refused and not stored', async () => {
  const storage = fakeStorage();
  const r = assertNoSecrets(await enterKey(hex0, 'Home phone', v1.payload, storage));
  assert.deepEqual(r, { screen: 'entry', code: 'wrongKeyId', text: `That key has ID ${id0}; this message needs ${id1}`, keyId: id1 });
  assert.deepEqual(storage.log, []);
});

test('enterKey: an invalid key is refused and not stored', async () => {
  for (const input of ['', 'zz', hex1.slice(1), `${hex1}0`, hex1.replace('a', ' '), null, 42]) {
    const storage = fakeStorage();
    const r = assertNoSecrets(await enterKey(input, '', v1.payload, storage));
    assert.deepEqual([r.screen, r.code, r.text], ['entry', 'badKey', TEXTS.badKey]);
    assert.deepEqual(storage.log, []);
  }
});

test('enterKey: storage full stays on the entry screen', async () => {
  // Ten items that aren't listed: Telegram refuses the write.
  const unlisted = fakeStorage(fullItems());
  const r = assertNoSecrets(await enterKey(hex1, '', v1.payload, unlisted));
  assert.deepEqual([r.screen, r.code, r.text, r.keyId], ['entry', 'storageFull', TEXTS.storageFull, id1]);
  assert.equal(unlisted.store.has(name1), false);
  assert.ok(!unlisted.log.includes('setItem names'));
  // Nine listed keys: refused from the list, before any write.
  const listed = fakeStorage(nineListed());
  const s = assertNoSecrets(await enterKey(hex1, 'Tenth', v1.payload, listed));
  assert.deepEqual([s.screen, s.code, s.text, s.keyId], ['entry', 'storageFull', TEXTS.storageFull, id1]);
  assert.deepEqual(listed.log, ['getItem names']);
});

test('enterKey: replaces an invalid stored item even when storage is otherwise full', async () => {
  const items = fullItems();
  delete items[Object.keys(items)[0]];
  items[name1] = 'zz';
  const storage = fakeStorage(items);
  const r = assertNoSecrets(await enterKey(hex1, '', v1.payload, storage));
  assert.equal(r.screen, 'message');
  assert.ok(storage.store.get(name1) === hex1);
  // No room was left for the names item: the message opens all the same.
  assert.equal(r.note, `Saved, but it couldn't be added to the list (ID ${id1})`);
  assert.equal(storage.store.has(NAMES_ITEM), false);
});

test("enterKey: the message opens even if the list can't be read or written", async () => {
  const cases = [['getItem', 'fail'], ['getItem', 'throw'], ['getItem', 'silent'], ['setItem', 'fail'], ['setItem', 'throw'], ['setItem', 'silent']];
  for (const [method, how] of cases) {
    const storage = fakeStorage({ [NAMES_ITEM]: pairs([id0, 'Office']) }, { mode: namesFail(method, how) });
    const r = assertNoSecrets(await enterKey(hex1, 'Home phone', v1.payload, storage, 20));
    assert.equal(r.screen, 'message', `${method} ${how}`);
    assert.ok(r.text === v1.plaintext);
    assert.equal(r.note, `Saved, but it couldn't be added to the list (ID ${id1})`);
    assert.ok(storage.store.get(name1) === hex1, 'the key is stored');
    assert.equal(namesOf(storage), pairs([id0, 'Office']), 'the list is as it was');
    // A list that couldn't be read is never written over.
    if (method === 'getItem') assert.ok(!storage.log.includes('setItem names'));
    assertWrites(storage);
  }
});

test('enterKey: a corrupt list is overwritten by the save', async () => {
  const storage = fakeStorage({ [NAMES_ITEM]: '{"oops"' });
  const r = await enterKey(hex1, '', v1.payload, storage);
  assert.deepEqual([r.screen, r.note], ['message', undefined]);
  assert.equal(namesOf(storage), pairs([id1, 'Key 1']));
  assertWrites(storage);
});

test('enterKey: storage failure, throw and timeout show the error screen', async () => {
  for (const [storage, want] of [
    [fakeStorage({}, { mode: { setItem: 'fail' } }), 'storageFailed'],
    [fakeStorage({}, { mode: { setItem: 'throw' } }), 'storageFailed'],
    [fakeStorage({}, { mode: { setItem: 'silent' } }), 'storageTimeout'],
  ]) {
    const r = assertNoSecrets(await enterKey(hex1, 'Home phone', v1.payload, storage, 20));
    assert.deepEqual([r.screen, r.code, r.enterKey], ['error', want, false]);
    // Without the key there is no list entry: the list is written second.
    assert.ok(!storage.log.includes('setItem names'));
  }
});

test('enterKey: a bad payload never reaches storage', async () => {
  const storage = fakeStorage();
  const r = await enterKey(hex1, 'Home phone', 'zz+', storage);
  assert.deepEqual([r.screen, r.code], ['error', 'badBase64']);
  assert.deepEqual(storage.log, []);
});

// ---- Key screen: the list, Add and Forget (Specification §13.3, docs/DECISIONS.md D8) -----------

test('listKeys: the stored names, in the order added', async () => {
  assert.deepEqual(await listKeys(fakeStorage()), { screen: 'keys', ok: true, keys: [] });
  const storage = fakeStorage({ [NAMES_ITEM]: pairs([id0, 'Home phone'], [id1, 'Key 1']), [name0]: hex0, [name1]: hex1 });
  const r = assertNoSecrets(await listKeys(storage));
  assert.deepEqual(r, { screen: 'keys', ok: true, keys: [{ keyId: id0, name: 'Home phone' }, { keyId: id1, name: 'Key 1' }] });
  assert.deepEqual(storage.log, ['getItem names'], 'one call: the keys themselves are not read');
  // A key stored before keys had names isn't listed, and a corrupt list reads as empty.
  assert.deepEqual((await listKeys(storageWith('k1'))).keys, []);
  assert.deepEqual((await listKeys(fakeStorage({ [NAMES_ITEM]: 'not json' }))).keys, []);
});

test('listKeys: storage failure and timeout show the error screen', async () => {
  const failed = await listKeys(fakeStorage({}, 'fail'));
  assert.deepEqual([failed.screen, failed.code, failed.text], ['error', 'storageFailed', TEXTS.storageFailed]);
  assert.equal((await listKeys(fakeStorage({}, 'throw'))).code, 'storageFailed');
  assert.equal((await listKeys(undefined)).code, 'storageFailed');
  assert.equal((await listKeys(fakeStorage({}, 'silent'), 20)).code, 'storageTimeout');
});

test('addKey: a named key and one left blank are stored and listed in the order added', async () => {
  const storage = fakeStorage();
  const a = assertNoSecrets(await addKey(hex0, ' Home phone ', storage));
  assert.deepEqual(a, {
    screen: 'keys', ok: true, code: 'saved', text: `Saved "Home phone" (ID ${id0})`, keyId: id0,
    keys: [{ keyId: id0, name: 'Home phone' }],
  });
  const b = assertNoSecrets(await addKey(typed1, '', storage));
  assert.equal(b.text, `Saved "Key 1" (ID ${id1})`);
  assert.deepEqual(b.keys, [{ keyId: id0, name: 'Home phone' }, { keyId: id1, name: 'Key 1' }]);
  assert.ok(storage.store.get(name0) === hex0 && storage.store.get(name1) === hex1, 'stored form');
  assert.equal(namesOf(storage), pairs([id0, 'Home phone'], [id1, 'Key 1']));
  // Each key is written before the list.
  assert.deepEqual(storage.log, ['getItem names', `setItem ${name0}`, 'setItem names', 'getItem names', `setItem ${name1}`, 'setItem names']);
  assertWrites(storage);
  assert.deepEqual(await listKeys(storage), { screen: 'keys', ok: true, keys: b.keys });
});

test('addKey: the same key again renames it, or keeps its name when left blank', async () => {
  const storage = fakeStorage();
  await addKey(hex0, 'Home phone', storage);
  await addKey(hex1, '', storage);
  const renamed = assertNoSecrets(await addKey(hex0, 'Office', storage));
  assert.equal(renamed.text, `Saved "Office" (ID ${id0})`);
  assert.equal(namesOf(storage), pairs([id0, 'Office'], [id1, 'Key 1']), 'renamed in place');
  const kept = await addKey(hex0, '', storage);
  assert.equal(kept.text, `Saved "Office" (ID ${id0})`);
  assert.equal(namesOf(storage), pairs([id0, 'Office'], [id1, 'Key 1']));
  assert.equal(storage.store.size, 3);
  assertWrites(storage);
});

test('addKey: a refused name stores nothing', async () => {
  const storage = fakeStorage();
  await addKey(hex0, 'Home phone', storage);
  storage.log.length = 0;
  const dup = assertNoSecrets(await addKey(hex1, 'Home phone', storage));
  assert.deepEqual(dup, { screen: 'keys', ok: false, code: 'duplicateName', text: 'Another key is already called "Home phone"', keyId: id1 });
  assert.deepEqual(storage.log, ['getItem names']);
  assert.equal(storage.store.has(name1), false);
  for (const [name, want] of [['x'.repeat(25), 'badName'], ['a\nb', 'badName'], [hex1, 'nameIsKey'], [hex0.slice(0, 24), 'nameIsKey']]) {
    const fresh = fakeStorage();
    for (const key of [hex1, 'nope', '']) {
      const r = assertNoSecrets(await addKey(key, name, fresh));
      assert.deepEqual(r, { screen: 'keys', ok: false, code: want, text: TEXTS[want], keyId: null });
    }
    assert.deepEqual(fresh.log, []);
  }
});

test('addKey: an invalid key, a full storage, overwriting at the limit', async () => {
  const bad = fakeStorage();
  assert.deepEqual(assertNoSecrets(await addKey('nope', 'Home phone', bad)), { screen: 'keys', ok: false, code: 'badKey', text: TEXTS.badKey, keyId: null });
  assert.deepEqual(bad.log, []);

  const full = fakeStorage(fullItems());
  const r = assertNoSecrets(await addKey(hex1, '', full));
  assert.deepEqual([r.screen, r.ok, r.code, r.text], ['keys', false, 'storageFull', TEXTS.storageFull]);
  assert.ok(!full.log.includes('setItem names'));

  const items = fullItems();
  delete items[Object.keys(items)[0]];
  items[name1] = hex1;
  const again = fakeStorage(items);
  const over = await addKey(hex1, '', again);
  assert.deepEqual([over.ok, over.code], [true, 'savedUnlisted'], 'same ID again is an overwrite; no room for the names item');
  assert.equal(again.store.size, MAX_ITEMS);
});

test('addKey: 9 listed keys are the limit', async () => {
  const storage = fakeStorage(nineListed());
  assert.equal(storage.store.size, MAX_ITEMS);
  const r = assertNoSecrets(await addKey(hex1, 'Tenth', storage));
  assert.deepEqual(r, { screen: 'keys', ok: false, code: 'storageFull', text: TEXTS.storageFull, keyId: id1 });
  assert.deepEqual(storage.log, ['getItem names'], 'refused from the list, before any write');
  // A row whose key is gone still counts: the owner sees 9 rows.
  await secureRemove(storage, 'key_00000003');
  assert.equal((await addKey(hex1, '', storage)).code, 'storageFull');
  // Forget on that row clears it. On Telegram for Android the forgotten key keeps
  // its place, so Telegram still refuses a new one: only Erase all keys makes room.
  assert.equal((await forgetKey('00000003', storage)).text, 'Forgot "Key 4" (ID 00000003)');
  assert.equal((await listKeys(storage)).keys.length, 8);
  const still = assertNoSecrets(await addKey(hex1, '', storage));
  assert.deepEqual([still.ok, still.code, still.text], [false, 'storageFull', TEXTS.storageFull]);
  assert.equal(storage.used, MAX_ITEMS);
  assert.equal(storage.store.has(name1), false);
  assertWrites(storage);
  assert.equal((await eraseKeys(storage)).code, 'erased');
  assert.equal((await addKey(hex1, '', storage)).text, `Saved "Key 1" (ID ${id1})`);
  assertWrites(storage, { erased: true });

  // Where a removed item is really deleted, the new key takes the freed number.
  const freeing = fakeStorage(nineListed(), { frees: true });
  assert.equal((await addKey(hex1, '', freeing)).code, 'storageFull');
  assert.equal((await forgetKey('00000003', freeing)).text, 'Forgot "Key 4" (ID 00000003)');
  assert.equal((await addKey(hex1, '', freeing)).text, `Saved "Key 4" (ID ${id1})`);
  assert.equal(freeing.store.size, MAX_ITEMS);
  assertWrites(freeing);

  // A listed key can be saved again and renamed at the limit.
  const atLimit = fakeStorage(nineListed([...nineIds.slice(0, 8), id1]));
  const renamed = await addKey(hex1, 'Renamed', atLimit);
  assert.deepEqual([renamed.ok, renamed.code, renamed.keys.length, renamed.keys[8].name], [true, 'saved', MAX_KEYS, 'Renamed']);
});

test('addKey: keys that are not listed count too (QUOTA_EXCEEDED)', async () => {
  // A key stored before keys had names, 8 listed keys and the names item: 10 items.
  const ids = nineIds.slice(0, 8);
  const items = { ...nineListed(ids), [name0]: hex0 };
  const storage = fakeStorage(items);
  assert.equal(storage.store.size, MAX_ITEMS);
  const r = assertNoSecrets(await addKey(hex1, '', storage));
  assert.deepEqual([r.ok, r.code, r.text], [false, 'storageFull', TEXTS.storageFull]);
  assert.deepEqual(storage.log, ['getItem names', `setItem ${name1}`]);
  assert.equal(namesOf(storage), nineListed(ids)[NAMES_ITEM], 'the list is unchanged');
  // Telegram for Android: forgetting the unlisted key by its ID frees no place.
  assert.equal((await forgetKey(id0, storage)).code, 'forgotten');
  assert.equal((await addKey(hex1, '', storage)).code, 'storageFull');
  // Where a removed item is really deleted, it makes room.
  const freeing = fakeStorage(items, { frees: true });
  assert.equal((await forgetKey(id0, freeing)).code, 'forgotten');
  assert.equal((await addKey(hex1, '', freeing)).code, 'saved');
});

test('addKey: when only the list write fails, the key is saved and adding it again fixes the list', async () => {
  for (const how of ['fail', 'throw', 'silent']) {
    let broken = true;
    const storage = fakeStorage({}, { mode: namesFail('setItem', how, () => broken) });
    const r = assertNoSecrets(await addKey(hex1, 'Home phone', storage, 20));
    assert.deepEqual(r, { screen: 'keys', ok: true, code: 'savedUnlisted', text: `Saved, but it couldn't be added to the list (ID ${id1})`, keyId: id1 });
    assert.ok(storage.store.get(name1) === hex1);
    assert.equal(storage.store.has(NAMES_ITEM), false);
    assert.deepEqual((await listKeys(storage)).keys, []);
    assert.equal((await openPayload(v1.payload, storage)).screen, 'message', 'the key works');
    broken = false;
    const again = await addKey(hex1, 'Home phone', storage, 20);
    assert.deepEqual([again.code, again.keys], ['saved', [{ keyId: id1, name: 'Home phone' }]]);
    assertWrites(storage);
  }
});

test('addKey: an unreadable list stops before anything is written; a corrupt one is overwritten', async () => {
  for (const [how, want] of [['fail', 'storageFailed'], ['throw', 'storageFailed'], ['silent', 'storageTimeout']]) {
    const storage = fakeStorage({}, { mode: namesFail('getItem', how) });
    const r = assertNoSecrets(await addKey(hex1, '', storage, 20));
    assert.deepEqual([r.screen, r.code], ['error', want]);
    assert.deepEqual(storage.log, ['getItem names']);
  }
  const corrupt = fakeStorage({ [NAMES_ITEM]: '[["nope"]]', [name0]: hex0 });
  const r = await addKey(hex1, 'Home phone', corrupt);
  assert.deepEqual(r.keys, [{ keyId: id1, name: 'Home phone' }]);
  assert.equal(namesOf(corrupt), pairs([id1, 'Home phone']));
  // The key the corrupt list lost is still stored: it opens its messages and is forgotten by its ID.
  assert.equal((await openPayload(v0.payload, corrupt)).screen, 'message');
  assert.equal((await findStoredKey(id0, corrupt)).ok, true);
  assertWrites(corrupt);
});

test('addKey: storage failure and timeout show the error screen', async () => {
  assert.deepEqual(Object.values(await addKey(hex1, '', fakeStorage({}, 'fail'))).slice(0, 2), ['error', 'storageFailed']);
  assert.equal((await addKey(hex1, '', fakeStorage({}, 'throw'))).code, 'storageFailed');
  assert.equal((await addKey(hex1, '', fakeStorage({}, 'silent'), 20)).code, 'storageTimeout');
  // The key write itself fails: nothing is listed.
  for (const [how, want] of [['fail', 'storageFailed'], ['throw', 'storageFailed'], ['silent', 'storageTimeout']]) {
    const storage = fakeStorage({}, { mode: { setItem: how } });
    assert.deepEqual(Object.values(await addKey(hex1, 'Home phone', storage, 20)).slice(0, 2), ['error', want]);
    assert.deepEqual(storage.log, ['getItem names', `setItem ${name1}`]);
  }
});

test('normalizeKeyId', () => {
  assert.equal(normalizeKeyId(' 630DCD29 \n'), '630dcd29');
  for (const v of ['', '630dcd2', '630dcd299', 'g30dcd29', '630d cd29', 'key_630dcd29', null, 42]) {
    assert.equal(normalizeKeyId(v), null, String(v));
  }
});

test('Forget from the list: the key is removed, then its row', async () => {
  const storage = fakeStorage({ [name0]: hex0, [name1]: hex1, [NAMES_ITEM]: pairs([id0, 'Home phone'], [id1, 'Key 1']) });
  const gone = assertNoSecrets(await forgetKey(id0, storage));
  assert.deepEqual(gone, {
    screen: 'keys', ok: true, code: 'forgottenNamed', text: `Forgot "Home phone" (ID ${id0})`, keyId: id0,
    keys: [{ keyId: id1, name: 'Key 1' }],
  });
  assert.deepEqual(storage.log, [`removeItem ${name0}`, 'getItem names', 'setItem names']);
  assert.equal(namesOf(storage), pairs([id1, 'Key 1']));
  assert.equal((await openPayload(v0.payload, storage)).screen, 'entry');
  assert.equal((await openPayload(v1.payload, storage)).screen, 'message', 'the other key is untouched');
  // The last one: the list is stored empty; the names item is never removed.
  const last = await forgetKey(id1, storage);
  assert.deepEqual([last.code, last.keys], ['forgottenNamed', []]);
  assert.equal(namesOf(storage), '[]');
  assertWrites(storage);
});

test('Forget: when the list step fails the row stays, and Forget on it again clears it', async () => {
  for (const [method, how] of [['setItem', 'fail'], ['setItem', 'silent'], ['getItem', 'fail'], ['getItem', 'throw']]) {
    let broken = true;
    const storage = fakeStorage({ [name1]: hex1, [NAMES_ITEM]: pairs([id1, 'Home phone']) }, { mode: namesFail(method, how, () => broken) });
    const r = assertNoSecrets(await forgetKey(id1, storage, 20));
    assert.deepEqual(r, {
      screen: 'keys', ok: true, code: 'forgottenNotCleared', keyId: id1,
      text: `Forgot the key with ID ${id1}, but the list couldn't be updated. If it is still listed, forget it again.`,
    });
    assert.equal(storage.store.has(name1), false, 'the key itself is gone');
    assert.equal(namesOf(storage), pairs([id1, 'Home phone']), 'its row is still listed');
    assert.equal((await openPayload(v1.payload, storage)).screen, 'entry');
    broken = false;
    const again = await forgetKey(id1, storage, 20);
    assert.deepEqual([again.code, again.keys], ['forgottenNamed', []]);
    assertWrites(storage);
  }
});

test('Forget by typed ID: a key that is not listed is confirmed, then removed', async () => {
  const storage = storageWith('k1');
  const found = assertNoSecrets(await findStoredKey(` ${id1.toUpperCase()} `, storage));
  assert.deepEqual(found, {
    screen: 'keys', ok: true, code: 'confirmForget', keyId: id1,
    text: `Forget the key with ID ${id1}? Messages that need it can't be opened until it is entered again.`,
  });
  assert.equal(storage.store.has(name1), true, 'nothing removed before confirmation');
  const gone = assertNoSecrets(await forgetKey(found.keyId, storage));
  assert.deepEqual(gone, { screen: 'keys', ok: true, code: 'forgotten', text: `Forgot the key with ID ${id1}`, keyId: id1, keys: [] });
  assert.deepEqual(storage.log, [`getItem ${name1}`, `removeItem ${name1}`, 'getItem names']);
  assert.equal(storage.store.has(NAMES_ITEM), false, 'no list is written for a key that was not listed');
  // Telegram for Android reads a removed item back as "null": it is gone.
  assert.equal((await findStoredKey(id1, storage)).code, 'noSuchKey');
  assert.equal((await openPayload(v1.payload, storage)).screen, 'entry');
  assertWrites(storage);
});

test('Forget by typed ID: a listed key loses its row too', async () => {
  const storage = fakeStorage({ [name0]: hex0, [name1]: hex1, [NAMES_ITEM]: pairs([id0, 'Home phone'], [id1, 'Key 1']) });
  assert.equal((await findStoredKey(id1, storage)).ok, true);
  const gone = await forgetKey(id1, storage);
  assert.deepEqual([gone.code, gone.text, gone.keys], ['forgottenNamed', `Forgot "Key 1" (ID ${id1})`, [{ keyId: id0, name: 'Home phone' }]]);
});

test('Forget: an invalid stored value can still be forgotten', async () => {
  const storage = storageWith('k1', 'zz');
  assert.equal((await findStoredKey(id1, storage)).ok, true);
});

test('Forget: a bad ID or a missing key ("null", "", null) is refused without removing', async () => {
  const bad = fakeStorage();
  assert.deepEqual(await findStoredKey('xyz', bad), { screen: 'keys', ok: false, code: 'badKeyId', text: TEXTS.badKeyId, keyId: null });
  assert.deepEqual(await forgetKey('xyz', bad), { screen: 'keys', ok: false, code: 'badKeyId', text: TEXTS.badKeyId, keyId: null });
  assert.deepEqual(await forgetKey('names', bad), { screen: 'keys', ok: false, code: 'badKeyId', text: TEXTS.badKeyId, keyId: null });
  assert.deepEqual(bad.log, []);
  for (const storage of [fakeStorage(), storageWith('k1', 'null'), storageWith('k1', '')]) {
    const r = await findStoredKey(id1, storage);
    assert.deepEqual(r, { screen: 'keys', ok: false, code: 'noSuchKey', text: `No key with ID ${id1} is stored on this phone`, keyId: id1 });
    assert.ok(!storage.log.some((e) => e.startsWith('removeItem')));
  }
});

test('Forget: storage failure, throw and timeout show the error screen', async () => {
  assert.equal((await findStoredKey(id1, fakeStorage({}, 'fail'))).code, 'storageFailed');
  assert.equal((await findStoredKey(id1, fakeStorage({}, 'silent'), 20)).code, 'storageTimeout');
  assert.equal((await forgetKey(id1, fakeStorage({}, 'throw'))).code, 'storageFailed');
  assert.equal((await forgetKey(id1, fakeStorage({}, 'fail'))).screen, 'error');
  assert.equal((await forgetKey(id1, fakeStorage({}, 'silent'), 20)).code, 'storageTimeout');
  // The key couldn't be removed, so its row is left alone.
  const storage = fakeStorage({ [name1]: hex1, [NAMES_ITEM]: pairs([id1, 'Home phone']) }, { mode: { removeItem: 'fail' } });
  assert.equal((await forgetKey(id1, storage)).screen, 'error');
  assert.deepEqual(storage.log, [`removeItem ${name1}`]);
});

// ---- Erase all keys (Specification §13.3, docs/DECISIONS.md D11) ----------------------------------

test('eraseKeys: empties the storage: keys, names and the places of forgotten keys', async () => {
  const storage = fakeStorage(
    { [name0]: hex0, [name1]: hex1, [NAMES_ITEM]: pairs([id0, 'Home phone'], [id1, 'Key 1']) },
    { removed: ['key_00000001'] },
  );
  const r = assertNoSecrets(await eraseKeys(storage));
  assert.deepEqual(r, { screen: 'keys', ok: true, code: 'erased', text: 'Erased all keys on this phone', keyId: null, keys: [] });
  assert.deepEqual(storage.log, ['clear', 'getItem names'], 'emptied, then the list is read back');
  assert.equal(storage.used, 0);
  assert.deepEqual((await listKeys(storage)).keys, []);
  assert.equal((await openPayload(v0.payload, storage)).screen, 'entry');
  assert.equal((await openPayload(v1.payload, storage)).screen, 'entry');
  assert.equal((await findStoredKey(id1, storage)).code, 'noSuchKey');
  // The keys the owner still needs are added again.
  assert.equal((await addKey(hex1, 'Home phone', storage)).text, `Saved "Home phone" (ID ${id1})`);
  assert.equal((await openPayload(v1.payload, storage)).screen, 'message');
  assertWrites(storage, { erased: true });
  // An empty storage is erased just the same.
  assert.equal((await eraseKeys(fakeStorage())).code, 'erased');
});

test('eraseKeys: frees a storage whose places are all held by forgotten keys (Telegram for Android)', async () => {
  // One key stored before keys had names and nine forgotten ones: 10 places in use, no list.
  const storage = fakeStorage({ [name0]: hex0 }, { removed: [...nineIds.slice(0, 8).map(itemName), name1] });
  assert.equal(storage.used, MAX_ITEMS);
  assert.deepEqual((await listKeys(storage)).keys, [], 'no keys listed');
  const fresh = 'ab'.repeat(32);
  const refused = assertNoSecrets(await addKey(fresh, 'Office', storage));
  assert.deepEqual([refused.ok, refused.code, refused.text], [false, 'storageFull', TEXTS.storageFull]);
  // A forgotten key still has its place, so it can be saved again; the list can't be created.
  const again = assertNoSecrets(await addKey(hex1, 'Home phone', storage));
  assert.deepEqual([again.ok, again.code], [true, 'savedUnlisted']);
  assert.equal(storage.store.has(NAMES_ITEM), false);
  // The entry screen is refused the same way for a key that is new to this phone.
  const stale = fakeStorage({ [name0]: hex0 }, { removed: nineIds.map(itemName) });
  const entry = assertNoSecrets(await enterKey(hex1, 'Home phone', v1.payload, stale));
  assert.deepEqual([entry.screen, entry.code, entry.text], ['entry', 'storageFull', TEXTS.storageFull]);

  assert.equal((await eraseKeys(storage)).code, 'erased');
  assert.equal(storage.used, 0);
  const saved = await addKey(fresh, 'Office', storage);
  assert.deepEqual([saved.code, saved.keys.map((k) => k.name)], ['saved', ['Office']]);
  assert.equal(storage.used, 2, 'the key and the list');
  assertWrites(storage, { erased: true });
});

test('eraseKeys: failure, throw and timeout show the error screen; a list that is still there is "not erased"', async () => {
  const items = { [name1]: hex1, [NAMES_ITEM]: pairs([id1, 'Home phone']) };
  for (const [how, want] of [['fail', 'storageFailed'], ['throw', 'storageFailed'], ['silent', 'storageTimeout']]) {
    const storage = fakeStorage(items, { mode: { clear: how } });
    const r = assertNoSecrets(await eraseKeys(storage, 20));
    assert.deepEqual([r.screen, r.code], ['error', want]);
    assert.deepEqual(storage.log, ['clear'], 'nothing else is tried');
    assert.ok(storage.store.get(name1) === hex1);
  }
  // Telegram for Android answers "done" to an erase that failed: the list read back says otherwise.
  const kept = fakeStorage(items, { mode: { clear: 'ignored' } });
  const r = assertNoSecrets(await eraseKeys(kept));
  assert.deepEqual(r, { screen: 'keys', ok: false, code: 'eraseFailed', text: "The keys couldn't be erased: they are still stored on this phone", keyId: null });
  assert.deepEqual(kept.log, ['clear', 'getItem names']);
  // The read back itself fails: an error, never "erased".
  for (const [how, want] of [['fail', 'storageFailed'], ['throw', 'storageFailed'], ['silent', 'storageTimeout']]) {
    const storage = fakeStorage(items, { mode: namesFail('getItem', how) });
    assert.deepEqual(Object.values(await eraseKeys(storage, 20)).slice(0, 2), ['error', want]);
  }
  // Nothing is restored after an erase, even where Telegram offers it.
  const restorable = fakeStorage(items, { restorable: { [NAMES_ITEM]: pairs([id1, 'Home phone']) } });
  assert.equal((await eraseKeys(restorable)).code, 'erased');
  assert.ok(!restorable.log.some((e) => e.startsWith('restoreItem')));
});

// ---- index.html (Specification §13.5) ---------------------------------------------------

test('index.html: the CSP is exactly the policy of §13.5 and comes first', () => {
  const section = spec.slice(spec.indexOf('### 13.5'), spec.indexOf('### 13.6'));
  const block = section.match(/```\n([\s\S]*?)```/)[1];
  const policy = block.trim().split('\n').map((l) => l.trim()).join(' ');
  assert.match(policy, /^default-src 'none';.*form-action 'none'$/);

  const metas = [...html.matchAll(/<meta http-equiv="Content-Security-Policy" content="([^"]*)">/g)];
  assert.equal(metas.length, 1);
  assert.equal(metas[0][1], policy);

  const head = html.slice(html.indexOf('<head>') + '<head>'.length, metas[0].index).trim();
  assert.equal(head, '<meta charset="utf-8">', 'only <meta charset> precedes the CSP');
  const cspAt = metas[0].index;
  for (const m of html.matchAll(/<(script|link|style|img|iframe|object|embed|base)\b/g)) {
    assert.ok(m.index > cspAt, `${m[1]} before the CSP`);
  }
});

test('index.html: scripts, metas, no inline code', () => {
  const scripts = [...html.matchAll(/<script\b([^>]*)>([\s\S]*?)<\/script>/g)];
  assert.deepEqual(
    scripts.map((s) => s[1].trim()),
    ['src="quiet.js"', 'src="vendor/telegram-web-app.js"', 'type="module" src="app.js"'],
  );
  for (const s of scripts) assert.equal(s[2], '', 'inline script');
  assert.equal((html.match(/<script\b/g) || []).length, scripts.length);
  assert.doesNotMatch(html, /\son[a-z]+\s*=/i, 'inline event handler');
  assert.doesNotMatch(html, /javascript:/i);
  assert.doesNotMatch(html, /<style\b/i);
  assert.match(html, /<meta name="viewport" content="[^"]+">/);
  assert.match(html, /<meta name="referrer" content="no-referrer">/);
  assert.match(html, /<meta name="format-detection" content="telephone=no, email=no, address=no">/);
  assert.match(html, /<link rel="icon" href="data:,">/);
  assert.match(html, /<link rel="stylesheet" href="style.css">/);
  assert.doesNotMatch(html, /https?:\/\//, 'no absolute URLs');
});

test('index.html: every screen can reach the key screen with a real button', () => {
  assert.match(html, /<footer>\s*<button type="button" id="key-button">Key<\/button>\s*<\/footer>/);
  assert.doesNotMatch(html, /<a\b/i, 'no links, no hash navigation');
  const ids = [
    'loading', 'message', 'error', 'entry', 'keys', 'msg-meta', 'msg-note', 'msg-text', 'copy', 'copy-status', 'error-text',
    'enter-key', 'entry-note', 'entry-name', 'entry-label', 'entry-input', 'entry-status', 'entry-save', 'key-list',
    'key-list-empty', 'list-status', 'add-name', 'add-input', 'add', 'add-status', 'forget-input', 'forget',
    'forget-confirm', 'forget-text', 'forget-yes', 'forget-no', 'forget-status', 'erase', 'erase-confirm', 'erase-text',
    'erase-yes', 'erase-no', 'erase-status', 'back',
  ];
  for (const id of ids) {
    assert.equal((html.match(new RegExp(`id="${id}"`, 'g')) || []).length, 1, id);
  }
  for (const id of ['entry', 'keys', 'message', 'error']) assert.match(html, new RegExp(`<section id="${id}" class="screen" hidden>`));
  // Both confirmations start hidden; Erase all keys is a button of its own, not a row action.
  for (const id of ['forget-confirm', 'erase-confirm']) assert.match(html, new RegExp(`<div id="${id}" class="confirm" hidden>`));
  assert.match(html, /<button type="button" id="erase">Erase all keys…<\/button>/);
  assert.match(html, /<button type="button" id="erase-yes" class="danger">Erase all keys<\/button>/);
});

test('index.html: key inputs are password fields that nothing remembers (§13.5)', () => {
  const inputs = [...html.matchAll(/<input\b([^>]*)>/g)].map((m) => m[1]);
  assert.equal(inputs.length, 5);
  for (const id of ['entry-input', 'add-input']) {
    const attrs = inputs.find((a) => a.includes(`id="${id}"`));
    for (const want of ['type="password"', 'autocomplete="off"', 'autocapitalize="off"', 'spellcheck="false"']) {
      assert.ok(attrs.includes(want), `${id}: ${want}`);
    }
  }
  const idField = inputs.find((a) => a.includes('id="forget-input"'));
  for (const want of ['type="text"', 'autocomplete="off"', 'autocapitalize="off"', 'spellcheck="false"']) assert.ok(idField.includes(want), want);
  assert.doesNotMatch(html, /<form\b/i, "no form: form-action 'none'");
  assert.doesNotMatch(html, /\bvalue=/, 'no prefilled value');
});

test('index.html: name inputs are plain text, at most 24 characters, and the key list starts empty', () => {
  const inputs = [...html.matchAll(/<input\b([^>]*)>/g)].map((m) => m[1]);
  for (const id of ['entry-name', 'add-name']) {
    const attrs = inputs.find((a) => a.includes(`id="${id}"`));
    for (const want of ['type="text"', 'autocomplete="off"', `maxlength="${MAX_NAME_LENGTH}"`]) assert.ok(attrs.includes(want), `${id}: ${want}`);
    // Each name field comes before its key field.
    assert.ok(html.indexOf(`id="${id}"`) < html.indexOf(`id="${id.replace('name', 'input')}"`), `${id} first`);
  }
  // The rows are built by app.js from the stored names: the page ships none.
  assert.match(html, /<ul id="key-list"><\/ul>/);
  assert.match(html, /<p id="key-list-empty" class="hint">No keys listed yet<\/p>/);
  assert.match(html, /can store up to 9 keys/);
  assert.doesNotMatch(html, /10 keys/);
});

// ---- Source scans (Specification §13.1, §13.5) ---------------------------------------------

const FORBIDDEN = [
  /innerHTML/, /outerHTML/, /insertAdjacentHTML/, /document\.write/, /\beval\b/, /\bFunction\s*\(/,
  /set(Timeout|Interval)\s*\(\s*['"`]/, /\bfetch\b/, /XMLHttpRequest/, /WebSocket/, /EventSource/,
  /sendBeacon/, /localStorage/, /sessionStorage/, /indexedDB/, /document\.cookie/, /CloudStorage/,
  /DeviceStorage/, /sendData/, /openLink/, /\bimport\s*\(/, /\bnode:/, /\bBuffer\b/, /\brequire\s*\(/,
  /\bprocess\./,
];

test('page scripts use no forbidden API (comments included)', () => {
  for (const [name, src] of Object.entries(sources)) {
    for (const banned of FORBIDDEN) assert.doesNotMatch(src, banned, `${name}: ${banned}`);
  }
  for (const name of ['app.js', 'crypto.js']) assert.doesNotMatch(sources[name], /\bconsole\./, `${name} logs`);
});

test('app.js uses only ready, expand, isVersionAtLeast and SecureStorage', () => {
  const src = sources['app.js'];
  const webAppMembers = new Set([...src.matchAll(/\bwebApp\.(\w+)/g)].map((m) => m[1]));
  assert.deepEqual([...webAppMembers].sort(), ['SecureStorage', 'expand', 'isVersionAtLeast', 'ready']);
  const telegramMembers = new Set([...src.matchAll(/\bTelegram\??\.(\w+)/g)].map((m) => m[1]));
  assert.deepEqual([...telegramMembers], ['WebApp']);
  assert.doesNotMatch(src, /\btg\.|themeParams|colorScheme/);
  // SecureStorage: get, set, restore and remove, and clear in one place only: secureClear, which
  // only eraseKeys calls, which only the confirmed Erase all keys runs (Specification §13.3, docs/DECISIONS.md D11).
  const storageCalls = new Set([...src.matchAll(/\bstorage\.(\w+)/g)].map((m) => m[1]));
  assert.deepEqual([...storageCalls].sort(), ['clear', 'getItem', 'removeItem', 'restoreItem', 'setItem']);
  assert.equal((src.match(/\.clear\s*\(/g) || []).length, 1);
  assert.equal((src.match(/\bsecureClear\(/g) || []).length, 2, 'defined, and called by eraseKeys');
  assert.equal((src.match(/\beraseKeys\(/g) || []).length, 2, 'defined, and called by the confirmation');
  assert.match(src, /el\('erase'\)\.addEventListener\('click', erase\)/, 'Erase all keys… only opens the confirmation');
  assert.match(src, /el\('erase-yes'\)\.addEventListener\('click', confirmErase\)/);
  assert.equal((src.match(/\bconfirmErase\b/g) || []).length, 4, 'the text and its one use, the handler and its one listener');
  // Item names: key_<keyId> from itemName(), and NAMES_ITEM for the list (docs/DECISIONS.md D8). No other.
  assert.equal((src.match(/`key_\$\{/g) || []).length, 1);
  assert.doesNotMatch(src, /['"]key_/);
  assert.equal((src.match(/['"]names['"]/g) || []).length, 1);
  // The rows of the list are built from elements and text, and Forget on a row is one handler on the list.
  assert.match(src, /createElement\('li'\)/);
  assert.equal((src.match(/keyList\.addEventListener\(/g) || []).length, 1);
});

test('quiet.js silences log, info and debug', () => {
  const calls = [];
  const fake = { log: (...a) => calls.push(a), info: (...a) => calls.push(a), debug: (...a) => calls.push(a), warn: () => 'w' };
  new globalThis.Function('console', sources['quiet.js'])(fake);
  fake.log('x');
  fake.info('x');
  fake.debug('x');
  assert.equal(calls.length, 0);
  assert.equal(fake.warn(), 'w');
});

// ---- Vendored script (Specification §1) --------------------------------------------------------

test('vendor/telegram-web-app.js matches the SHA-256 recorded in §1', () => {
  const row = spec.split('\n').find((l) => l.startsWith('| `telegram-web-app.js`'));
  const recorded = row.match(/SHA-256 `([0-9a-f]{64})`/)[1];
  const bytes = readFileSync(new URL('../vendor/telegram-web-app.js', import.meta.url));
  assert.equal(createHash('sha256').update(bytes).digest('hex'), recorded);
  assert.equal(bytes.length, Number(row.match(/([\d,]+) B/)[1].replace(/,/g, '')));
});

// ---- Hosting files (Specification §13.1, §13.6) ------------------------------------------------

const specPolicy = () => {
  const section = spec.slice(spec.indexOf('### 13.5'), spec.indexOf('### 13.6'));
  return section.match(/```\n([\s\S]*?)```/)[1].trim().split('\n').map((l) => l.trim()).join(' ');
};
const shellList = (src, name) => src.match(new RegExp(`^${name}=\\(([^)]*)\\)`, 'm'))[1].trim().split(/\s+/);

test('stage.sh and verify.sh deploy and check exactly the §13.1 deployed files', () => {
  const line = spec.slice(spec.indexOf('- **Deployed files:**'), spec.indexOf('Nothing under `test/`'));
  const deployed = [...line.matchAll(/`([^`]+)`/g)].map((m) => m[1]);
  assert.equal(deployed.length, 6);
  const stage = read('../host/stage.sh');
  const verify = read('../host/verify.sh');
  assert.deepEqual(shellList(stage, 'FILES').sort(), [...deployed].sort());
  assert.deepEqual(shellList(verify, 'FILES').sort(), [...deployed].sort());
  assert.deepEqual(shellList(stage, 'HOST_FILES'), ['_headers', '404.html']);
  for (const p of ['test/harness.html', 'package.json', 'testvectors/crypto-v1.json', '_headers']) {
    assert.ok(shellList(verify, 'ABSENT').includes(p), `verify.sh checks ${p} is 404`);
  }
});

test('Cloudflare _headers: nosniff, no-referrer, no-cache and the §13.5 CSP, no frame-ancestors', () => {
  const headers = read('../host/cloudflare/_headers');
  const rules = headers.split('\n').filter((l) => l && !l.startsWith('#'));
  assert.deepEqual(rules.slice(0, 1), ['/*']);
  const pairs = Object.fromEntries(rules.slice(1).map((l) => {
    assert.match(l, /^ {2}[A-Za-z-]+: \S/);
    const i = l.indexOf(':');
    return [l.slice(0, i).trim(), l.slice(i + 1).trim()];
  }));
  assert.deepEqual(pairs, {
    'X-Content-Type-Options': 'nosniff',
    'Referrer-Policy': 'no-referrer',
    'Cache-Control': 'no-cache',
    'Content-Security-Policy': specPolicy(),
  });
  assert.doesNotMatch(rules.join('\n'), /frame-ancestors|X-Frame-Options/i, 'Telegram Web frames the page');
});

test('Cloudflare 404.html is static: no scripts, styles, links or handlers', () => {
  const page = read('../host/cloudflare/404.html');
  assert.match(page, /<meta charset="utf-8">\s*<meta http-equiv="Content-Security-Policy" content="default-src 'none'">/);
  assert.doesNotMatch(page, /<(script|style|link|img|iframe|a)\b/i);
  assert.doesNotMatch(page, /\son[a-z]+\s*=/i);
  assert.doesNotMatch(page, /https?:\/\//);
});
