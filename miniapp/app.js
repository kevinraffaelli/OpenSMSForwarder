// SMS Forwarder Mini App: screens, reading the payload, key storage and
// display (Specification §13.1–§13.5).
//
// The pure helpers and flows are exported for the Node tests
// (miniapp/test/app.test.js); main() runs only in a page where Telegram's
// script has loaded. quiet.js has silenced the log methods before Telegram's
// script ran, and this module never logs. Decrypted text is only ever set with
// textContent, and it is removed from the page as soon as the message screen is
// left. A typed key is read out of its field and the field cleared on every
// submit; results carry key IDs and key names only, never key hex.
//
// Telegram.WebApp is used only for ready, expand, isVersionAtLeast and
// SecureStorage (getItem, setItem, restoreItem and removeItem, plus its clear
// method for Erase all keys and nothing else); the theme arrives as CSS
// variables set by Telegram's script (style.css).
//
// SecureStorage holds one key_<keyId> item per key and one more item, `names`:
// the list of key IDs and names behind the key screen (Specification §13.3,
// docs/DECISIONS.md D8). A key is always written before the list and removed before
// it, so a failed second step never blocks a message or keeps a forgotten key.
//
// Telegram for Android keeps the place of a removed item (it stores the text
// "null" in it), so there the 10 places fill up with every item name ever
// written. Erase all keys empties the storage, after the owner confirmed
// (Specification §13.3, docs/DECISIONS.md D11).

import {
  ERROR_MESSAGES,
  PayloadError,
  decodePayload,
  decryptPayload,
  importDecryptKey,
  keyIdOfHex,
  parseKeyHex,
} from './crypto.js';

/** How long getItem, setItem, removeItem and the erase may take before the page gives up. */
export const STORAGE_TIMEOUT_MS = 5000;

/** SecureStorage needs Bot API 9.0 (Specification §13.3, §13.6). */
export const MIN_VERSION = '9.0';

/** SecureStorage holds at most this many items per user per bot (Specification §13.3). */
export const MAX_ITEMS = 10;

/** One item is the name list, so a phone holds at most this many keys (Specification §13.3). */
export const MAX_KEYS = MAX_ITEMS - 1;

/** The one item that isn't a key: the list of key IDs and names (Specification §13.3). */
export const NAMES_ITEM = 'names';

/** A key name is at most this many characters (code points). */
export const MAX_NAME_LENGTH = 24;

/** The error Telegram reports when setItem would exceed MAX_ITEMS (Specification §13.3). */
export const QUOTA_EXCEEDED = 'QUOTA_EXCEEDED';

/**
 * Texts for conditions outside the payload error codes (Specification §13.3,
 * §13.4). `{keyId}` is replaced with the key ID in question, `{otherId}` with a
 * typed key's own ID and `{name}` with a key's name.
 */
export const TEXTS = Object.freeze({
  update: 'Update Telegram to read encrypted SMSs',
  storageFailed: "This Telegram app can't store keys securely. Open the message in Telegram for Android or iOS.",
  storageTimeout: "Telegram didn't answer: open this from the Read button in Telegram",
  // Forgetting doesn't free a place on Telegram for Android (Specification §13.3).
  storageFull:
    "This phone's key storage is full. Forgetting a key may not free its place: use Erase all keys on the Key screen, then add the keys you need again.",
  invalidStoredKey: 'The stored key for ID {keyId} is invalid',
  unexpected: "Something went wrong: this message can't be opened here",
  enterKeyFor: 'Enter the key for ID {keyId}',
  wrongKeyId: 'That key has ID {otherId}; this message needs {keyId}',
  // The same text as the Config screen's (SetupText.BAD_KEY). Never echoes the input.
  badKey: 'Enter the key as 64 hex digits (0–9, a–f). Spaces and dashes are ignored.',
  badKeyId: 'Enter a key ID: 8 hex digits',
  badName: 'Enter a name of up to 24 characters, or leave it blank',
  // Never echoes the input: it may be a key typed into the wrong field.
  nameIsKey: 'That name looks like a key. Type the key in the Key field and a short name here.',
  duplicateName: 'Another key is already called "{name}"',
  noSuchKey: 'No key with ID {keyId} is stored on this phone',
  confirmForget: "Forget the key with ID {keyId}? Messages that need it can't be opened until it is entered again.",
  confirmForgetNamed: 'Forget "{name}" (ID {keyId})? Messages that need it can\'t be opened until it is entered again.',
  forgotten: 'Forgot the key with ID {keyId}',
  forgottenNamed: 'Forgot "{name}" (ID {keyId})',
  forgottenNotCleared: "Forgot the key with ID {keyId}, but the list couldn't be updated. If it is still listed, forget it again.",
  saved: 'Saved "{name}" (ID {keyId})',
  savedUnlisted: "Saved, but it couldn't be added to the list (ID {keyId})",
  confirmErase: 'Erase all keys and names on this phone? No message can be opened here until its key is entered again.',
  erased: 'Erased all keys on this phone',
  eraseFailed: "The keys couldn't be erased: they are still stored on this phone",
});

/** A SecureStorage call that failed: 'storageFailed', 'storageTimeout' or 'storageFull'. */
export class StorageError extends Error {
  constructor(code) {
    super(code);
    this.name = 'StorageError';
    this.code = code;
  }
}

// ---- Pure helpers -------------------------------------------------------------

/**
 * The raw value of `m` in a location hash (Specification §13.2), or null if
 * there is no `m` parameter. Telegram appends its own launch parameters after
 * ours with '&'. The value is not decoded in any way: '+' stays '+' and '%2B'
 * stays '%2B', which the strict payload decoder then rejects.
 */
export function readM(hash) {
  if (typeof hash !== 'string') return null;
  const body = hash.startsWith('#') ? hash.slice(1) : hash;
  for (const param of body.split('&')) {
    if (param.startsWith('m=')) return param.slice(2);
  }
  return null;
}

/**
 * Whether a SecureStorage value means "no item". Telegram for Android returns
 * the string "null" for a removed item (Specification §11, §13.3); a real key
 * is 64 hex digits, so it can't collide with any of these.
 */
export function isMissingValue(value) {
  return value === null || value === undefined || value === '' || value === 'null';
}

/** The first screen: 'update', 'keys' (opened without m) or 'open'. */
export function chooseStart({ versionOk, m }) {
  if (!versionOk) return 'update';
  return m === null ? 'keys' : 'open';
}

/**
 * The text for a payload error code or a TEXTS code, with the IDs and the name
 * filled in. The name goes in last, so a name that contains "{keyId}" stays as
 * the owner typed it.
 */
export function errorText(code, keyId, otherId, name) {
  const template = Object.hasOwn(ERROR_MESSAGES, code) ? ERROR_MESSAGES[code] : Object.hasOwn(TEXTS, code) ? TEXTS[code] : null;
  if (typeof template !== 'string') throw new Error('unknown error code');
  return template
    .replace('{keyId}', () => keyId ?? '')
    .replace('{otherId}', () => otherId ?? '')
    .replace('{name}', () => name ?? '');
}

/** A typed key ID (Forget): 8 hex digits, surrounding whitespace and case ignored; else null. */
export function normalizeKeyId(input) {
  if (typeof input !== 'string') return null;
  const id = input.trim().toLowerCase();
  return /^[0-9a-f]{8}$/.test(id) ? id : null;
}

/** The item of one key (Specification §13.3). The only other item is NAMES_ITEM. */
export function itemName(keyId) {
  return `key_${keyId}`;
}

// ---- Key names (Specification §13.3, docs/DECISIONS.md D8) -------------------------------

/** Not allowed in a name: control characters, lone surrogates, line and paragraph separators. */
const NAME_FORBIDDEN = /[\p{Cc}\p{Cs}\p{Zl}\p{Zp}]/u;

/** 16 or more hex digits once spaces and dashes are gone: key material, not a name. */
const LOOKS_LIKE_KEY = /^[0-9a-f]{16,}$/i;

/**
 * A typed name: {name} (trimmed; '' when left blank) or {error}. 'nameIsKey'
 * is a name that looks like a key typed into the wrong field, which is never
 * stored or shown again; 'badName' is one that is too long or holds a control
 * character.
 */
export function normalizeName(input) {
  if (input === undefined || input === null) return { name: '' };
  if (typeof input !== 'string') return { error: 'badName' };
  const name = input.trim();
  if (name === '') return { name };
  if (LOOKS_LIKE_KEY.test(name.replace(/[\s-]/g, ''))) return { error: 'nameIsKey' };
  if (NAME_FORBIDDEN.test(name) || [...name].length > MAX_NAME_LENGTH) return { error: 'badName' };
  return { name };
}

/**
 * The stored list → [{keyId, name}] in the order added. Read strictly:
 * anything but a JSON array of at most MAX_KEYS [8 lowercase hex, valid name]
 * pairs with no repeated ID or name counts as an empty list, which the next
 * save then overwrites.
 */
export function parseNames(value) {
  if (typeof value !== 'string') return [];
  let pairs;
  try {
    pairs = JSON.parse(value);
  } catch {
    return [];
  }
  if (!Array.isArray(pairs) || pairs.length > MAX_KEYS) return [];
  const list = [];
  for (const pair of pairs) {
    if (!Array.isArray(pair) || pair.length !== 2) return [];
    const [keyId, name] = pair;
    if (typeof keyId !== 'string' || !/^[0-9a-f]{8}$/.test(keyId)) return [];
    if (typeof name !== 'string' || name === '' || normalizeName(name).name !== name) return [];
    if (list.some((entry) => entry.keyId === keyId || entry.name === name)) return [];
    list.push({ keyId, name });
  }
  return list;
}

/** The stored form of a list: a JSON array of [keyId, name] pairs. It never holds a key. */
export function encodeNames(list) {
  return JSON.stringify(list.map(({ keyId, name }) => [keyId, name]));
}

/** The name of a key added with the name left blank: "Key N", N the lowest number not in use. */
export function defaultName(list) {
  for (let n = 1; ; n += 1) {
    const name = `Key ${n}`;
    if (!list.some((entry) => entry.name === name)) return name;
  }
}

/**
 * The list after saving `keyId` under `name` ('' when left blank): {list, name}
 * or {error}. A new key goes last; a listed key keeps its place, and its name
 * too when `name` is blank. 'duplicateName': another key has that name.
 * 'storageFull': a new key when MAX_KEYS are listed.
 */
export function upsertName(list, keyId, name) {
  const index = list.findIndex((entry) => entry.keyId === keyId);
  if (name !== '' && list.some((entry, i) => i !== index && entry.name === name)) return { error: 'duplicateName' };
  if (index === -1 && list.length >= MAX_KEYS) return { error: 'storageFull' };
  const chosen = name !== '' ? name : index === -1 ? defaultName(list) : list[index].name;
  const entry = { keyId, name: chosen };
  return { list: index === -1 ? [...list, entry] : list.map((old, i) => (i === index ? entry : old)), name: chosen };
}

/** The list without `keyId`. */
export function removeName(list, keyId) {
  return list.filter((entry) => entry.keyId !== keyId);
}

// ---- Results ---------------------------------------------------------------------

/** {screen: 'message', text, part, parts, keyId} or {screen: 'error', code, text, keyId, enterKey}. */
function errorResult(code, keyId, enterKey = false) {
  return { screen: 'error', code, text: errorText(code, keyId), keyId: keyId ?? null, enterKey };
}

/** The entry screen for `keyId`: `text` is the note (after opening) or the status (after a submit). */
function entryResult(code, keyId, otherId, name) {
  return { screen: 'entry', code, text: errorText(code, keyId, otherId, name), keyId };
}

/**
 * A key-screen outcome: `ok` says whether the action happened (or, for Forget,
 * may go on). `keys` is the list as it now stands, [{keyId, name}], when the
 * flow knows it: the page then draws its rows again.
 */
function keysResult(ok, code, keyId, name, keys) {
  const result = { screen: 'keys', ok, code, text: errorText(code, keyId, undefined, name), keyId: keyId ?? null };
  if (keys) result.keys = keys;
  return result;
}

// ---- SecureStorage adapter (Specification §13.3) ----------------------------------

/**
 * One SecureStorage call as a promise. `start(callback)` makes the call;
 * `onAnswer(error, value, canRestore)` turns Telegram's answer into the result
 * or throws a StorageError. Telegram's script throws synchronously below Bot
 * API 9.0, its error strings are undocumented (it defaults to 'UNKNOWN_ERROR'),
 * and outside Telegram no callback ever fires: a throw is 'storageFailed', and
 * the call is cut off after `timeoutMs` (null: never). Only the first answer
 * counts.
 */
function storageRequest(start, timeoutMs, onAnswer) {
  return new Promise((resolve, reject) => {
    let settled = false;
    let timer;
    const finish = (error, result) => {
      if (settled) return;
      settled = true;
      if (timer !== undefined) clearTimeout(timer);
      if (error) reject(error);
      else resolve(result);
    };
    if (timeoutMs !== null) timer = setTimeout(() => finish(new StorageError('storageTimeout')), timeoutMs);
    try {
      start((error, value, canRestore) => {
        if (settled) return;
        try {
          finish(null, onAnswer(error, value, canRestore));
        } catch (e) {
          finish(e);
        }
      });
    } catch {
      finish(new StorageError('storageFailed'));
    }
  });
}

/** getItem → {value, canRestore}; rejects with StorageError. */
export function secureGet(storage, key, timeoutMs = STORAGE_TIMEOUT_MS) {
  return storageRequest((callback) => storage.getItem(key, callback), timeoutMs, (error, value, canRestore) => {
    if (error) throw new StorageError('storageFailed');
    return { value, canRestore: canRestore === true };
  });
}

/** setItem; rejects with StorageError: 'storageFull' for QUOTA_EXCEEDED. */
export function secureSet(storage, key, value, timeoutMs = STORAGE_TIMEOUT_MS) {
  return storageRequest((callback) => storage.setItem(key, value, callback), timeoutMs, (error, stored) => {
    if (error === QUOTA_EXCEEDED) throw new StorageError('storageFull');
    if (error || stored === false) throw new StorageError('storageFailed');
    return undefined;
  });
}

/** removeItem; rejects with StorageError. */
export function secureRemove(storage, key, timeoutMs = STORAGE_TIMEOUT_MS) {
  return storageRequest((callback) => storage.removeItem(key, callback), timeoutMs, (error, removed) => {
    if (error || removed === false) throw new StorageError('storageFailed');
    return undefined;
  });
}

/**
 * Empties the storage: every item of this bot on this phone, forgotten ones
 * included (Specification §13.3, docs/DECISIONS.md D11). Only eraseKeys calls it.
 * Rejects with StorageError.
 */
export function secureClear(storage, timeoutMs = STORAGE_TIMEOUT_MS) {
  return storageRequest((callback) => storage.clear(callback), timeoutMs, (error, cleared) => {
    if (error || cleared === false) throw new StorageError('storageFailed');
    return undefined;
  });
}

/**
 * restoreItem → the restored value, or null if the owner declined or anything
 * failed. No timeout: Telegram waits for the owner's answer to its permission
 * prompt.
 */
export function secureRestore(storage, key) {
  return storageRequest((callback) => storage.restoreItem(key, callback), null, (error, value) => (error ? null : value)).catch(
    () => null,
  );
}

/**
 * The stored list of key names: getItem, then restoreItem if Telegram says it
 * can restore the item on this device. An absent or malformed item is an empty
 * list. Rejects with StorageError from getItem.
 */
export async function readNames(storage, timeoutMs = STORAGE_TIMEOUT_MS) {
  const stored = await secureGet(storage, NAMES_ITEM, timeoutMs);
  let value = stored.value;
  if (isMissingValue(value) && stored.canRestore) value = await secureRestore(storage, NAMES_ITEM);
  return isMissingValue(value) ? [] : parseNames(value);
}

/** Stores the list of key names; an empty list is stored too, never removed. Rejects with StorageError. */
export function writeNames(storage, list, timeoutMs = STORAGE_TIMEOUT_MS) {
  return secureSet(storage, NAMES_ITEM, encodeNames(list), timeoutMs);
}

// ---- Key flows (Specification §13.3) -----------------------------------------------

/**
 * Parses and imports a key from storage or from the owner. Resolves to
 * {key, keyId} (a non-extractable CryptoKey), or null if it isn't a valid key.
 * The hex text is dropped once imported.
 */
async function importValue(value) {
  let hex = parseKeyHex(value);
  if (hex === null) return null;
  try {
    return await importDecryptKey(hex);
  } catch {
    return null;
  } finally {
    hex = null;
  }
}

/**
 * Finds the key for `keyId`: getItem, then restoreItem if Telegram says it can
 * restore the item on this device. Resolves to {status: 'found', key},
 * {status: 'missing'} or {status: 'invalid'} (a stored value that isn't a key,
 * or a key with another ID). Rejects with StorageError from getItem; a failed
 * or declined restore counts as missing.
 */
export async function lookupKey(storage, keyId, timeoutMs = STORAGE_TIMEOUT_MS) {
  const name = itemName(keyId);
  const stored = await secureGet(storage, name, timeoutMs);
  let value = stored.value;
  stored.value = null;
  if (isMissingValue(value) && stored.canRestore) value = await secureRestore(storage, name);
  if (isMissingValue(value)) return { status: 'missing' };
  const imported = await importValue(value);
  value = null;
  if (imported === null || imported.keyId !== keyId) return { status: 'invalid' };
  return { status: 'found', key: imported.key };
}

async function decryptResult(imported, decoded) {
  try {
    const text = await decryptPayload(imported.key, imported.keyId, decoded);
    return { screen: 'message', text, part: decoded.part, parts: decoded.parts, keyId: decoded.keyId };
  } catch (e) {
    if (e instanceof PayloadError) return errorResult(e.code, decoded.keyId);
    throw e;
  }
}

function decodeOrError(m) {
  try {
    return { decoded: decodePayload(m) };
  } catch (e) {
    if (e instanceof PayloadError) return { error: errorResult(e.code) };
    throw e;
  }
}

/**
 * Opens one payload (Specification §13.2–§13.4): decode and check the header,
 * find key_<keyId>, decrypt. Resolves to a message result, an entry result
 * (no key: {screen: 'entry', code: 'keyMismatch', text, keyId}) or an error
 * result. An error or entry result never carries decrypted text.
 */
export async function openPayload(m, storage, timeoutMs = STORAGE_TIMEOUT_MS) {
  const { decoded, error } = decodeOrError(m);
  if (error) return error;
  const keyId = decoded.keyId;
  let found;
  try {
    found = await lookupKey(storage, keyId, timeoutMs);
  } catch (e) {
    if (e instanceof StorageError) return errorResult(e.code, keyId);
    throw e;
  }
  if (found.status === 'missing') return entryResult('keyMismatch', keyId);
  if (found.status === 'invalid') return errorResult('invalidStoredKey', keyId, true);
  return decryptResult({ key: found.key, keyId }, decoded);
}

/**
 * The entry screen's Save (Specification §13.3): the name must be acceptable
 * (it is checked first, so a key typed into the name field is refused before
 * anything else), and the typed key must be valid and have the payload's key
 * ID. The key is then stored as key_<keyId> (64 lowercase hex digits), listed
 * under its name, and the payload decrypted. Resolves to a message result, an
 * entry result whose text is the status (badName, nameIsKey, badKey,
 * wrongKeyId, duplicateName, storageFull) or an error result (the key couldn't
 * be stored).
 *
 * The list is best effort here: if it can't be read or written, the key is
 * stored all the same and the message opens, with `note` saying it isn't
 * listed.
 */
export async function enterKey(input, nameInput, m, storage, timeoutMs = STORAGE_TIMEOUT_MS) {
  const { decoded, error } = decodeOrError(m);
  if (error) return error;
  const keyId = decoded.keyId;
  const typed = normalizeName(nameInput);
  if (typed.error) return entryResult(typed.error, keyId);
  let hex = parseKeyHex(input);
  try {
    if (hex === null) return entryResult('badKey', keyId);
    const imported = await importDecryptKey(hex);
    if (imported.keyId !== keyId) return entryResult('wrongKeyId', keyId, imported.keyId);
    let planned = null;
    try {
      planned = upsertName(await readNames(storage, timeoutMs), keyId, typed.name);
    } catch (e) {
      if (!(e instanceof StorageError)) throw e;
    }
    if (planned && planned.error) return entryResult(planned.error, keyId, undefined, typed.name);
    try {
      await secureSet(storage, itemName(keyId), hex, timeoutMs);
    } catch (e) {
      if (!(e instanceof StorageError)) throw e;
      return e.code === 'storageFull' ? entryResult('storageFull', keyId) : errorResult(e.code, keyId);
    }
    hex = null;
    let listed = false;
    if (planned) {
      try {
        await writeNames(storage, planned.list, timeoutMs);
        listed = true;
      } catch (e) {
        if (!(e instanceof StorageError)) throw e;
      }
    }
    const result = await decryptResult(imported, decoded);
    if (!listed && result.screen === 'message') result.note = errorText('savedUnlisted', keyId);
    return result;
  } finally {
    hex = null;
  }
}

/**
 * The key screen's list: the stored names, {screen: 'keys', ok: true, keys}.
 * A storage failure is an error result: the page says so and stops.
 */
export async function listKeys(storage, timeoutMs = STORAGE_TIMEOUT_MS) {
  try {
    return { screen: 'keys', ok: true, keys: await readNames(storage, timeoutMs) };
  } catch (e) {
    if (e instanceof StorageError) return errorResult(e.code);
    throw e;
  }
}

/**
 * The key screen's Add: any valid key, stored as key_<keyId> and then listed
 * under its name ("Key N" when left blank). Adding a stored key again with a
 * new name renames it. Resolves to a keys result (saved with the new list;
 * savedUnlisted when only the list couldn't be written; badName, nameIsKey,
 * badKey, duplicateName, storageFull) or an error result. Nothing is written
 * unless the name and the key are both acceptable.
 */
export async function addKey(input, nameInput, storage, timeoutMs = STORAGE_TIMEOUT_MS) {
  const typed = normalizeName(nameInput);
  if (typed.error) return keysResult(false, typed.error);
  let hex = parseKeyHex(input);
  try {
    if (hex === null) return keysResult(false, 'badKey');
    const keyId = await keyIdOfHex(hex);
    let planned;
    try {
      planned = upsertName(await readNames(storage, timeoutMs), keyId, typed.name);
      if (planned.error) return keysResult(false, planned.error, keyId, typed.name);
      await secureSet(storage, itemName(keyId), hex, timeoutMs);
    } catch (e) {
      if (!(e instanceof StorageError)) throw e;
      return e.code === 'storageFull' ? keysResult(false, 'storageFull', keyId) : errorResult(e.code, keyId);
    }
    hex = null;
    try {
      await writeNames(storage, planned.list, timeoutMs);
    } catch (e) {
      if (!(e instanceof StorageError)) throw e;
      return keysResult(true, 'savedUnlisted', keyId);
    }
    return keysResult(true, 'saved', keyId, planned.name, planned.list);
  } finally {
    hex = null;
  }
}

/**
 * Forget by a typed key ID (a key that isn't listed), first half: checks that
 * key_<id> exists. Resolves to keys result ok (confirmForget, with the
 * normalized keyId), badKeyId or noSuchKey, or an error result. The stored
 * value itself is not kept, and one that isn't a valid key can still be
 * forgotten. Forget from a row of the list skips this check, so a row whose
 * key is already gone can still be cleared.
 */
export async function findStoredKey(idInput, storage, timeoutMs = STORAGE_TIMEOUT_MS) {
  const keyId = normalizeKeyId(idInput);
  if (keyId === null) return keysResult(false, 'badKeyId');
  let exists;
  try {
    const stored = await secureGet(storage, itemName(keyId), timeoutMs);
    exists = !isMissingValue(stored.value);
    stored.value = null;
  } catch (e) {
    if (e instanceof StorageError) return errorResult(e.code, keyId);
    throw e;
  }
  return exists ? keysResult(true, 'confirmForget', keyId) : keysResult(false, 'noSuchKey', keyId);
}

/**
 * Forget, after the owner confirmed: removeItem(itemName(id)), then the list
 * without that key. The key goes first, so a failure never leaves a forgotten
 * key behind. Resolves to a keys result: forgottenNamed or forgotten (a key
 * that wasn't listed) with the new list, forgottenNotCleared when the key is
 * gone but the list couldn't be read or written (its row stays, and Forget on
 * it again clears it), badKeyId, or an error result when the key itself
 * couldn't be removed.
 */
export async function forgetKey(keyId, storage, timeoutMs = STORAGE_TIMEOUT_MS) {
  const id = normalizeKeyId(keyId);
  if (id === null) return keysResult(false, 'badKeyId');
  try {
    await secureRemove(storage, itemName(id), timeoutMs);
  } catch (e) {
    if (e instanceof StorageError) return errorResult(e.code, id);
    throw e;
  }
  try {
    const list = await readNames(storage, timeoutMs);
    const entry = list.find((listed) => listed.keyId === id);
    if (!entry) return keysResult(true, 'forgotten', id, undefined, list);
    const rest = removeName(list, id);
    await writeNames(storage, rest, timeoutMs);
    return keysResult(true, 'forgottenNamed', id, entry.name, rest);
  } catch (e) {
    if (!(e instanceof StorageError)) throw e;
    return keysResult(true, 'forgottenNotCleared', id);
  }
}

/**
 * Erase all keys, after the owner confirmed (Specification §13.3,
 * docs/DECISIONS.md D11): the storage is emptied, which is the only way to free the places of
 * forgotten keys on Telegram for Android. The names item is then read back,
 * because that client reports an erase that failed as done: a list that is
 * still there means nothing was erased. Resolves to a keys result (erased,
 * with the empty list; eraseFailed, with the rows left as they are) or an
 * error result.
 */
export async function eraseKeys(storage, timeoutMs = STORAGE_TIMEOUT_MS) {
  try {
    await secureClear(storage, timeoutMs);
    const left = await secureGet(storage, NAMES_ITEM, timeoutMs);
    if (!isMissingValue(left.value)) return keysResult(false, 'eraseFailed');
  } catch (e) {
    if (e instanceof StorageError) return errorResult(e.code);
    throw e;
  }
  return keysResult(true, 'erased', undefined, undefined, []);
}

/** The line above the text: "Part i of n · Key ID xxxxxxxx" (Specification §13.4). */
export function messageMeta({ part, parts, keyId }) {
  const key = `Key ID ${keyId}`;
  return parts > 1 ? `Part ${part} of ${parts} · ${key}` : key;
}

// ---- Page -----------------------------------------------------------------------

function main(webApp, doc) {
  const el = (id) => doc.getElementById(id);
  const msgText = el('msg-text');
  const keyList = el('key-list');
  const confirmBox = el('forget-confirm');
  // The confirmation sits just before this line unless it is under a row of the list.
  const confirmHome = el('forget-status');
  const eraseBox = el('erase-confirm');
  const m = readM(globalThis.location.hash);
  const storage = webApp.SecureStorage;
  // Every screen change bumps this, so a late result never replaces a screen
  // the owner moved to.
  let generation = 0;
  let lastError = null; // The error screen's result, for Enter key.
  let listed = []; // The rows of the key list: [{keyId, name}].
  let pendingForget = null; // {keyId, statusId}: the key awaiting confirmation and where its outcome goes.

  try {
    webApp.ready();
    webApp.expand();
  } catch {
    // Not fatal: the version check below decides.
  }
  let versionOk = false;
  try {
    versionOk = webApp.isVersionAtLeast(MIN_VERSION) === true;
  } catch {
    versionOk = false;
  }

  const setBusy = (busy) => {
    for (const button of doc.querySelectorAll('main button')) button.disabled = busy;
    doc.body.dataset.busy = String(busy);
  };

  const hideConfirm = () => {
    confirmBox.hidden = true;
    el('forget-text').textContent = '';
    pendingForget = null;
    // Back to its own place, so drawing the rows again never drops it.
    confirmHome.before(confirmBox);
  };

  const hideErase = () => {
    eraseBox.hidden = true;
    el('erase-text').textContent = '';
  };

  /** Draws the key list: one row per key, with its name, its ID and Forget. */
  const renderKeys = (keys) => {
    hideConfirm();
    listed = keys;
    keyList.textContent = '';
    for (const { keyId, name } of keys) {
      const row = doc.createElement('li');
      row.className = 'key-row';
      const label = doc.createElement('div');
      label.className = 'key-label';
      const nameLine = doc.createElement('span');
      nameLine.className = 'key-name';
      nameLine.textContent = name;
      const idLine = doc.createElement('span');
      idLine.className = 'key-id';
      idLine.textContent = `ID ${keyId}`;
      label.append(nameLine, idLine);
      const button = doc.createElement('button');
      button.type = 'button';
      button.dataset.keyId = keyId;
      button.textContent = 'Forget…';
      row.append(label, button);
      keyList.append(row);
    }
    el('key-list-empty').hidden = keys.length > 0;
  };

  const show = (id, code) => {
    generation += 1;
    setBusy(false);
    for (const section of doc.querySelectorAll('.screen')) section.hidden = section.id !== id;
    if (id !== 'message') {
      msgText.textContent = '';
      el('msg-meta').textContent = '';
    }
    // Typed keys never outlive their screen (Specification §13.5).
    for (const input of doc.querySelectorAll('input')) input.value = '';
    for (const status of doc.querySelectorAll('.status')) status.textContent = '';
    hideConfirm();
    hideErase();
    if (id !== 'keys') renderKeys([]);
    doc.body.dataset.screen = id;
    if (code) doc.body.dataset.error = code;
    else delete doc.body.dataset.error;
  };

  /** Runs one flow; its result is used only if the owner is still on the same screen. */
  const run = (pending, onResult) => {
    const mine = ++generation;
    setBusy(true);
    pending
      .catch(() => errorResult('unexpected'))
      .then((result) => {
        if (mine !== generation) return;
        setBusy(false);
        onResult(result);
      });
  };

  const showError = (result) => {
    lastError = result;
    el('error-text').textContent = result.text;
    el('enter-key').hidden = !result.enterKey;
    show('error', result.code);
  };

  const showUpdate = () => showError({ code: 'update', text: TEXTS.update, keyId: null, enterKey: false });

  const showMessage = (result) => {
    show('message');
    el('msg-meta').textContent = messageMeta(result);
    el('msg-note').textContent = result.note ?? '';
    msgText.textContent = result.text;
  };

  const showEntry = (result) => {
    show('entry', result.code);
    el('entry-note').textContent = result.text;
    el('entry-label').textContent = errorText('enterKeyFor', result.keyId);
    el('entry-input').focus();
  };

  /** The key screen: the stored list is read first, so the rows are there when it shows. */
  const showKeys = () => {
    if (!versionOk) return showUpdate();
    show('loading');
    run(listKeys(storage), (result) => {
      if (result.screen !== 'keys') return showError(result);
      show('keys');
      renderKeys(result.keys);
      el('back').hidden = m === null;
      return undefined;
    });
    return undefined;
  };

  const showResult = (result) => {
    if (result.screen === 'message') showMessage(result);
    else if (result.screen === 'entry') showEntry(result);
    else showError(result);
  };

  const open = () => {
    show('loading');
    run(openPayload(m, storage), showResult);
  };

  /** Reads a field and clears it at once, so a typed key leaves the DOM on every submit. */
  const take = (id) => {
    const input = el(id);
    const value = input.value;
    input.value = '';
    return value;
  };

  /**
   * A refused submit keeps the typed name for another try, unless the name
   * itself looked like a key: that one is removed from the page at once.
   */
  const dropKeyLikeName = (field, result) => {
    if (result.code === 'nameIsKey') field.value = '';
  };

  const saveEntry = () => {
    el('entry-status').textContent = '';
    const nameField = el('entry-name');
    run(enterKey(take('entry-input'), nameField.value, m, storage), (result) => {
      if (result.screen !== 'entry') return showResult(result);
      dropKeyLikeName(nameField, result);
      el('entry-status').textContent = result.text;
      return undefined;
    });
  };

  const add = () => {
    el('add-status').textContent = '';
    const nameField = el('add-name');
    run(addKey(take('add-input'), nameField.value, storage), (result) => {
      if (result.screen !== 'keys') return showError(result);
      if (result.ok) nameField.value = '';
      else dropKeyLikeName(nameField, result);
      if (result.keys) renderKeys(result.keys);
      el('add-status').textContent = result.text;
      return undefined;
    });
  };

  const clearForgetStatus = () => {
    el('list-status').textContent = '';
    el('forget-status').textContent = '';
  };

  /** Forget… on a row: the confirmation opens under that row at once, with no storage call. */
  const forgetRow = (event) => {
    const button = event.target.closest('button[data-key-id]');
    if (!button) return;
    const entry = listed.find((row) => row.keyId === button.dataset.keyId);
    if (!entry) return;
    hideConfirm();
    hideErase();
    clearForgetStatus();
    pendingForget = { keyId: entry.keyId, statusId: 'list-status' };
    el('forget-text').textContent = errorText('confirmForgetNamed', entry.keyId, undefined, entry.name);
    button.closest('li').append(confirmBox);
    confirmBox.hidden = false;
  };

  /** Forget… for a typed key ID: a key that isn't in the list. */
  const forget = () => {
    hideConfirm();
    hideErase();
    clearForgetStatus();
    run(findStoredKey(el('forget-input').value, storage), (result) => {
      if (result.screen !== 'keys') return showError(result);
      if (!result.ok) {
        el('forget-status').textContent = result.text;
        return undefined;
      }
      pendingForget = { keyId: result.keyId, statusId: 'forget-status' };
      el('forget-text').textContent = result.text;
      confirmBox.hidden = false;
      return undefined;
    });
  };

  const confirmForget = () => {
    const pending = pendingForget;
    hideConfirm();
    if (pending === null) return;
    run(forgetKey(pending.keyId, storage), (result) => {
      if (result.screen !== 'keys') return showError(result);
      if (result.ok && pending.statusId === 'forget-status') el('forget-input').value = '';
      if (result.keys) renderKeys(result.keys);
      el(pending.statusId).textContent = result.text;
      return undefined;
    });
  };

  /** Erase all keys…: the confirmation opens at once, with no storage call. */
  const erase = () => {
    hideConfirm();
    clearForgetStatus();
    el('erase-status').textContent = '';
    el('erase-text').textContent = TEXTS.confirmErase;
    eraseBox.hidden = false;
  };

  const confirmErase = () => {
    hideErase();
    run(eraseKeys(storage), (result) => {
      if (result.screen !== 'keys') return showError(result);
      if (result.keys) {
        renderKeys(result.keys);
        // Nothing said about a key that is gone stays on the screen.
        for (const status of doc.querySelectorAll('#keys .status')) status.textContent = '';
      }
      el('erase-status').textContent = result.text;
      return undefined;
    });
  };

  const copy = async () => {
    const text = msgText.textContent;
    let ok = false;
    try {
      if (globalThis.navigator.clipboard && globalThis.navigator.clipboard.writeText) {
        await globalThis.navigator.clipboard.writeText(text);
        ok = true;
      }
    } catch {
      ok = false;
    }
    if (!ok) ok = copyBySelection(doc, msgText);
    el('copy-status').textContent = ok ? 'Copied' : "Couldn't copy: select the text and copy it";
  };

  /**
   * Enter in a field presses its button, or moves on to the next field: there
   * is no <form> (form-action 'none').
   */
  const onEnter = (inputId, targetId) => {
    el(inputId).addEventListener('keydown', (event) => {
      if (event.key !== 'Enter') return;
      event.preventDefault();
      const target = el(targetId);
      if (target.tagName === 'INPUT') target.focus();
      else if (!target.disabled) target.click();
    });
  };

  el('key-button').addEventListener('click', showKeys);
  el('enter-key').addEventListener('click', () => {
    if (lastError && lastError.keyId) showEntry({ code: lastError.code, text: lastError.text, keyId: lastError.keyId });
  });
  el('entry-save').addEventListener('click', saveEntry);
  el('add').addEventListener('click', add);
  keyList.addEventListener('click', forgetRow);
  el('forget').addEventListener('click', forget);
  el('forget-yes').addEventListener('click', confirmForget);
  el('forget-no').addEventListener('click', hideConfirm);
  el('erase').addEventListener('click', erase);
  el('erase-yes').addEventListener('click', confirmErase);
  el('erase-no').addEventListener('click', hideErase);
  el('back').addEventListener('click', open);
  el('copy').addEventListener('click', copy);
  onEnter('entry-name', 'entry-input');
  onEnter('entry-input', 'entry-save');
  onEnter('add-name', 'add-input');
  onEnter('add-input', 'add');
  onEnter('forget-input', 'forget');

  const start = chooseStart({ versionOk, m });
  if (start === 'update') showUpdate();
  else if (start === 'keys') showKeys();
  else open();
}

/** Fallback for Copy: select the text and use the legacy copy command. */
function copyBySelection(doc, node) {
  try {
    const selection = doc.getSelection();
    const range = doc.createRange();
    range.selectNodeContents(node);
    selection.removeAllRanges();
    selection.addRange(range);
    const ok = doc.execCommand('copy');
    if (ok) selection.removeAllRanges();
    return ok;
  } catch {
    return false;
  }
}

const webApp = typeof document !== 'undefined' ? globalThis.Telegram?.WebApp : undefined;
if (webApp) main(webApp, document);
