// Generates testvectors/crypto-v1.json, the shared test vectors for the v1
// payload format (Specification §12.2, §12.4, §12.5).
//
//   node testvectors/generate-crypto-v1.mjs           write crypto-v1.json
//   node testvectors/generate-crypto-v1.mjs --check   fail unless the file is byte-identical
//
// Independent of both app implementations: Node >= 20 and node:crypto only.
// Deterministic: fixed keys and nonces, so the output never changes.
//
// v1 is permanent (AGENTS.md). Existing vectors are part of that contract:
// add new vectors at the end of a list, never change or remove existing ones.
// Each nonce derives from its vector's unique name, so additions leave every
// existing vector byte-for-byte unchanged; run with --check before and after.

import { createCipheriv, createDecipheriv, createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import process from 'node:process';

const OUT = new URL('./crypto-v1.json', import.meta.url);

const VERSION = 0x01;
const HEADER = 7;
const NONCE = 12;
const TAG = 16;
const OVERHEAD = HEADER + NONCE + TAG;
const MAX_PARTS = 3;
const L = 3000;

function assert(cond, msg) {
  if (!cond) throw new Error(`assertion failed: ${msg}`);
}

// ---- Keys (Specification §12.1) ----------------------------------------------

function keyId(keyBytes) {
  return createHash('sha256').update(keyBytes).digest().subarray(0, 4);
}

const KEYS = {
  k0: '00'.repeat(32),
  k1: Array.from({ length: 32 }, (_, i) => i.toString(16).padStart(2, '0')).join(''),
};
// Independent anchors, confirmed with openssl:
//   printf <hex> | xxd -r -p | openssl dgst -sha256 -binary | xxd -p -l 4
const KEY_ID_ANCHORS = { k0: '66687aad', k1: '630dcd29' };
for (const [name, hex] of Object.entries(KEYS)) {
  assert(keyId(Buffer.from(hex, 'hex')).toString('hex') === KEY_ID_ANCHORS[name], `key id ${name}`);
}

// ---- Budgets (Specification §12.4) -------------------------------------------

function partBudget(urlLength, maxUrl = L) {
  return Math.floor(((maxUrl - urlLength - 3) * 3) / 4) - OVERHEAD;
}

// Expected values are hard-coded, worked out by hand from the formula.
const BUDGETS = [
  { L: 3000, urlLength: 10, budget: 2205 },
  { L: 3000, urlLength: 11, budget: 2204 },
  { L: 3000, urlLength: 45, budget: 2179 },
  { L: 3000, urlLength: 46, budget: 2178 },
  { L: 3000, urlLength: 512, budget: 1828 },
  { L: 2048, urlLength: 11, budget: 1490 },
  { L: 2048, urlLength: 45, budget: 1465 },
  { L: 2048, urlLength: 512, budget: 1114 },
];
for (const b of BUDGETS) {
  assert(partBudget(b.urlLength, b.L) === b.budget, `budget L=${b.L} url=${b.urlLength}`);
}
const B45 = partBudget(45); // 2179, a typical Mini App URL
const B46 = partBudget(46); // 2178
const B512 = partBudget(512); // 1828, the longest allowed Mini App URL

// ---- Sealing (Specification §12.2) ------------------------------------------

const nonceLabels = new Set();
/**
 * A distinct nonce per payload, derived from a unique label (usually the
 * vector's name), so adding a vector never changes any other vector.
 */
function nonceFor(label) {
  assert(!nonceLabels.has(label), `unique nonce label ${label}`);
  nonceLabels.add(label);
  return createHash('sha256').update(`crypto-v1 nonce ${label}`).digest().subarray(0, NONCE);
}

function paddedLength(len, budget) {
  return Math.min(Math.ceil((len + 1) / 256) * 256, budget);
}

function pad(plaintext, budget) {
  const padded = Buffer.alloc(paddedLength(plaintext.length, budget));
  plaintext.copy(padded);
  padded[plaintext.length] = 0x80;
  return padded;
}

function header(keyHex, part, parts, version = VERSION) {
  return Buffer.concat([
    Buffer.from([version]),
    keyId(Buffer.from(keyHex, 'hex')),
    Buffer.from([part, parts]),
  ]);
}

/** header ‖ nonce ‖ AES-256-GCM(padded, aad = header) ‖ tag, as raw bytes. */
function sealRaw(keyHex, hdr, padded, nonce) {
  const cipher = createCipheriv('aes-256-gcm', Buffer.from(keyHex, 'hex'), nonce, { authTagLength: TAG });
  cipher.setAAD(hdr);
  const ct = Buffer.concat([cipher.update(padded), cipher.final()]);
  return Buffer.concat([hdr, nonce, ct, cipher.getAuthTag()]);
}

const b64u = (buf) => buf.toString('base64url'); // RFC 4648 §5, no padding

// ---- Strict reference decoder (checks the vectors themselves) ----------------
// Check order per docs/DECISIONS.md ("Payload errors"); error codes per Specification §12.5.

function decode(payload, keyHex) {
  if (!/^[A-Za-z0-9_-]+$/.test(payload) || payload.length % 4 === 1) return { error: 'badBase64' };
  const bytes = Buffer.from(payload, 'base64url');
  if (b64u(bytes) !== payload) return { error: 'badBase64' }; // non-canonical trailing bits
  if (bytes[0] !== VERSION) return { error: 'unknownVersion' };
  if (bytes.length < OVERHEAD + 1) return { error: 'tooShort' };
  const part = bytes[5];
  const parts = bytes[6];
  if (!(part >= 1 && part <= parts && parts <= MAX_PARTS)) return { error: 'badPart' };
  if (!bytes.subarray(1, 5).equals(keyId(Buffer.from(keyHex, 'hex')))) return { error: 'keyMismatch' };
  let padded;
  try {
    const d = createDecipheriv('aes-256-gcm', Buffer.from(keyHex, 'hex'), bytes.subarray(HEADER, HEADER + NONCE), {
      authTagLength: TAG,
    });
    d.setAAD(bytes.subarray(0, HEADER));
    d.setAuthTag(bytes.subarray(bytes.length - TAG));
    padded = Buffer.concat([d.update(bytes.subarray(HEADER + NONCE, bytes.length - TAG)), d.final()]);
  } catch {
    return { error: 'authFailed' };
  }
  let end = padded.length;
  while (end > 0 && padded[end - 1] === 0x00) end -= 1;
  if (end === 0 || padded[end - 1] !== 0x80) return { error: 'badPadding' };
  let text;
  try {
    text = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(padded.subarray(0, end - 1));
  } catch {
    return { error: 'badUtf8' };
  }
  return { part, parts, text };
}

// ---- Plaintexts (Specification §12.3) ----------------------------------------

const enc = (s) => Buffer.from(s, 'utf8');

/** ASCII text of exactly `size` bytes, starting with the §12.3 header lines. */
function asciiOfSize(head, size) {
  let s = head;
  const filler = 'The quick brown fox jumps over the lazy dog 0123456789. ';
  while (enc(s).length < size) s += filler;
  s = s.slice(0, size);
  assert(enc(s).length === size, 'ascii size');
  return s;
}

/** Mixed 1-, 2-, 3- and 4-byte UTF-8 text of exactly `size` bytes. */
function mixedOfSize(head, size) {
  const pieces = ['Pay ', 'é', '中文', '😀', ' R1 234,56 '];
  let s = head;
  for (let i = 0; ; i += 1) {
    const next = pieces[i % pieces.length];
    if (enc(s + next).length > size) break;
    s += next;
  }
  while (enc(s).length < size) s += '.';
  assert(enc(s).length === size, 'mixed size');
  return s;
}

const TS = '2026-11-15T10:14:00';
const SHORT = `SMS from +27825550100\n${TS}\nYour OTP is 123456. Do not share it.`;

// ---- Valid vectors -----------------------------------------------------------

const valid = [];

function addValid(name, keyName, part, parts, text, budget) {
  const nonce = nonceFor(name);
  const pt = enc(text);
  assert(pt.length <= budget - 1, `${name}: fits budget`);
  const hdr = header(KEYS[keyName], part, parts);
  const payload = b64u(sealRaw(KEYS[keyName], hdr, pad(pt, budget), nonce));
  const v = {
    name,
    key: keyName,
    nonceHex: nonce.toString('hex'),
    part,
    parts,
    budget,
    plaintext: text,
    plaintextHex: pt.toString('hex'),
    paddedLength: paddedLength(pt.length, budget),
    headerHex: hdr.toString('hex'),
    payload,
  };
  const r = decode(payload, KEYS[keyName]);
  assert(r.text === text && r.part === part && r.parts === parts, `${name}: round trip`);
  valid.push(v);
}

addValid('ascii-short', 'k1', 1, 1, SHORT, B45);
addValid('utf8-multibyte', 'k1', 1, 1, `SMS from Café\n${TS}\nRésumé 中文 😀 done`, B45);
const MB = `SMS from MyBank\n2026-11-15T22:05:31\n`;
addValid('three-part-1of3', 'k0', 1, 3, `${MB}Part one of a long statement.`, B45);
addValid('three-part-2of3', 'k0', 2, 3, `${MB}Part two: balance R 12 345,67.`, B45);
addValid('three-part-3of3', 'k0', 3, 3, `${MB}Part three ends here…`, B45);
addValid('bucket-254', 'k1', 1, 1, asciiOfSize(`SMS from +27825550100\n${TS}\n`, 254), B45);
addValid('bucket-255', 'k1', 1, 1, asciiOfSize(`SMS from +27825550100\n${TS}\n`, 255), B45);
addValid('bucket-256', 'k1', 1, 1, asciiOfSize(`SMS from +27825550100\n${TS}\n`, 256), B45);
addValid('budget-minus-one', 'k1', 1, 1, mixedOfSize(`SMS from +27825550100\n${TS}\n`, B45 - 1), B45);
addValid('roundup-capped', 'k1', 1, 2, mixedOfSize(`SMS from +27825550100\n${TS}\n`, 2050), B45);
addValid('url46-budget-minus-one', 'k0', 2, 2, asciiOfSize(`SMS from MyBank\n${TS}\n`, B46 - 1), B46);
addValid('url512-budget-minus-one', 'k1', 1, 1, mixedOfSize(`SMS from MyBank\n${TS}\n`, B512 - 1), B512);
addValid('empty-plaintext', 'k1', 1, 1, '', B45);
addValid('nul-before-marker', 'k1', 1, 1, `SMS from 12345\n${TS}\nends with NUL\u0000`, B45);
// A leading U+FEFF is kept as text, not stripped as a BOM (TextDecoder ignoreBOM: true).
addValid('leading-bom-kept', 'k1', 1, 1, `\ufeffSMS from 12345\n${TS}\nstarts with U+FEFF`, B45);

const URL_LENGTH_FOR_BUDGET = { [B45]: 45, [B46]: 46, [B512]: 512 };
for (const v of valid) {
  assert(v.paddedLength <= v.budget, `${v.name}: padded within budget`);
  assert(v.payload.length + 3 + URL_LENGTH_FOR_BUDGET[v.budget] <= L, `${v.name}: button URL within L`);
}
const byName = (n) => valid.find((v) => v.name === n);
assert(byName('bucket-254').paddedLength === 256, 'bucket-254 pads to 256');
assert(byName('bucket-255').paddedLength === 256, 'bucket-255 pads to 256');
assert(byName('bucket-256').paddedLength === 512, 'bucket-256 pads to 512');
assert(byName('budget-minus-one').paddedLength === B45, 'budget-minus-one pads to budget');
assert(byName('roundup-capped').paddedLength === B45, 'roundup-capped is capped');

// ---- Invalid vectors ---------------------------------------------------------

const invalid = [];

function addInvalid(name, keyName, payload, error) {
  const r = decode(payload, KEYS[keyName]);
  assert(r.error === error, `${name}: expected ${error}, got ${r.error ?? 'ok'}`);
  invalid.push({ name, key: keyName, payload, error });
}

/** A fresh valid payload (raw bytes) with its own nonce. */
function baseBytes(label, keyName, text, budget, part = 1, parts = 1) {
  return sealRaw(KEYS[keyName], header(KEYS[keyName], part, parts), pad(enc(text), budget), nonceFor(label));
}

function withChar(s, i, c) {
  return s.slice(0, i) + c + s.slice(i + 1);
}

/** Sets an unused low bit of the last base64url char (it must have unused bits). */
function nonCanonical(bytes) {
  assert(bytes.length % 3 !== 0, 'non-canonical needs trailing bits');
  const s = b64u(bytes);
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';
  const idx = alphabet.indexOf(s[s.length - 1]);
  assert((idx & 1) === 0, 'canonical last char has a zero low bit');
  return s.slice(0, -1) + alphabet[idx | 1];
}

// badBase64
{
  const s = b64u(baseBytes('base:badBase64', 'k1', SHORT, B45)); // 291 bytes → 388 chars
  assert(s.length % 4 === 0, 'base length');
  addInvalid('badBase64-plus', 'k1', withChar(s, 40, '+'), 'badBase64');
  addInvalid('badBase64-slash', 'k1', withChar(s, 41, '/'), 'badBase64');
  addInvalid('badBase64-space', 'k1', withChar(s, 42, ' '), 'badBase64');
  addInvalid('badBase64-length-1-mod-4', 'k1', `${s}A`, 'badBase64');
  addInvalid('badBase64-empty', 'k1', '', 'badBase64');
  const s547 = b64u(baseBytes('base:badBase64-547', 'k1', asciiOfSize(SHORT, 300), B45)); // 547 bytes
  addInvalid('badBase64-padding-equals', 'k1', `${s547}==`, 'badBase64');
  addInvalid('badBase64-equals-inside', 'k1', withChar(s, 43, '='), 'badBase64');
  addInvalid('badBase64-noncanonical-4-bits', 'k1', nonCanonical(Buffer.from(s547, 'base64url')), 'badBase64');
  const b2213 = baseBytes('base:badBase64-2213', 'k1', asciiOfSize(SHORT, B46 - 1), B46); // 2213 bytes
  addInvalid('badBase64-noncanonical-2-bits', 'k1', nonCanonical(b2213), 'badBase64');
}

// unknownVersion
{
  const b = baseBytes('base:unknownVersion', 'k1', SHORT, B45);
  const v0 = Buffer.from(b);
  v0[0] = 0x00;
  addInvalid('unknownVersion-0x00', 'k1', b64u(v0), 'unknownVersion');
  const v2 = Buffer.from(b);
  v2[0] = 0x02;
  addInvalid('unknownVersion-0x02', 'k1', b64u(v2), 'unknownVersion');
}

// tooShort
{
  const b = baseBytes('base:tooShort', 'k1', SHORT, B45);
  addInvalid('tooShort-35-bytes', 'k1', b64u(b.subarray(0, 35)), 'tooShort');
  addInvalid('tooShort-header-only', 'k1', b64u(b.subarray(0, HEADER)), 'tooShort');
}

// badPart: each encrypted with its own header as AAD, so only the part check catches it.
for (const [name, part, parts] of [
  ['badPart-part-0', 0, 1],
  ['badPart-part-gt-parts', 3, 2],
  ['badPart-parts-4', 1, 4],
]) {
  const hdr = header(KEYS.k1, part, parts);
  addInvalid(name, 'k1', b64u(sealRaw(KEYS.k1, hdr, pad(enc(SHORT), B45), nonceFor(name))), 'badPart');
}

// keyMismatch: sealed with k1, opened with k0.
addInvalid('keyMismatch-other-key', 'k0', b64u(baseBytes('keyMismatch-other-key', 'k1', SHORT, B45)), 'keyMismatch');

// authFailed
{
  const b = baseBytes('base:authFailed', 'k1', SHORT, B45);
  const ct = Buffer.from(b);
  ct[HEADER + NONCE + 5] ^= 0x01;
  addInvalid('authFailed-ciphertext-bit', 'k1', b64u(ct), 'authFailed');
  const tag = Buffer.from(b);
  tag[tag.length - 1] ^= 0x80;
  addInvalid('authFailed-tag-bit', 'k1', b64u(tag), 'authFailed');
  const nonce = Buffer.from(b);
  nonce[HEADER] ^= 0x01;
  addInvalid('authFailed-nonce-bit', 'k1', b64u(nonce), 'authFailed');
  const two = baseBytes('authFailed-part-changed', 'k1', SHORT, B45, 1, 2);
  two[5] = 2; // part 1/2 → 2/2 after encryption; passes the part check
  addInvalid('authFailed-part-changed', 'k1', b64u(two), 'authFailed');
}

// badPadding: correctly encrypted, wrong padding inside.
{
  const seal = (name, padded) => b64u(sealRaw(KEYS.k1, header(KEYS.k1, 1, 1), padded, nonceFor(name)));
  addInvalid('badPadding-no-marker', 'k1', seal('badPadding-no-marker', enc(asciiOfSize(SHORT, 256))), 'badPadding');
  const nonZero = pad(enc(SHORT), B45);
  nonZero[nonZero.length - 1] = 0x01;
  addInvalid('badPadding-nonzero-after-marker', 'k1', seal('badPadding-nonzero-after-marker', nonZero), 'badPadding');
  addInvalid('badPadding-all-zeros', 'k1', seal('badPadding-all-zeros', Buffer.alloc(256)), 'badPadding');
}

// badUtf8: correct padding around invalid UTF-8.
{
  const head = enc(`SMS from 12345\n${TS}\n`);
  for (const [name, bad] of [
    ['badUtf8-ff', [0x61, 0xff, 0x62]],
    ['badUtf8-surrogate', [0xed, 0xa0, 0x80]],
    ['badUtf8-truncated', [0xe4, 0xb8]],
  ]) {
    const pt = Buffer.concat([head, Buffer.from(bad)]);
    addInvalid(name, 'k1', b64u(sealRaw(KEYS.k1, header(KEYS.k1, 1, 1), pad(pt, B45), nonceFor(name))), 'badUtf8');
  }
}

// ---- Output ------------------------------------------------------------------

const ERROR_ORDER = [
  'badBase64',
  'unknownVersion',
  'tooShort',
  'badPart',
  'keyMismatch',
  'authFailed',
  'badPadding',
  'badUtf8',
];
const INCOMPLETE = 'This message link is incomplete';
const DAMAGED = "Can't decrypt: this message is damaged or was altered";
const errorMessages = {
  badBase64: INCOMPLETE,
  unknownVersion: 'Made by a newer SMS Forwarder: update the Mini App',
  tooShort: INCOMPLETE,
  badPart: DAMAGED,
  keyMismatch: 'No key for ID {keyId} on this phone',
  authFailed: DAMAGED,
  badPadding: DAMAGED,
  badUtf8: DAMAGED,
};
{
  const names = [...valid, ...invalid].map((v) => v.name);
  assert(new Set(names).size === names.length, 'unique vector names');
}
for (const code of ERROR_ORDER) {
  assert(invalid.some((v) => v.error === code), `a vector for ${code}`);
}

const doc = {
  description:
    'SMS Forwarder v1 payload test vectors (Specification §12). Generated by ' +
    'testvectors/generate-crypto-v1.mjs; do not edit by hand. Existing vectors are permanent.',
  version: 1,
  constants: { VERSION, HEADER, NONCE, TAG, OVERHEAD, MAX_PARTS, MAX_BUTTON_URL_LENGTH: L },
  keys: Object.fromEntries(Object.entries(KEYS).map(([n, hex]) => [n, { hex, id: KEY_ID_ANCHORS[n] }])),
  keyParsing: {
    valid: [
      { name: 'lowercase', input: KEYS.k1, hex: KEYS.k1 },
      { name: 'uppercase', input: KEYS.k1.toUpperCase(), hex: KEYS.k1 },
      {
        name: 'mixed-case',
        input: 'F0e1D2c3B4a5968778695A4b3C2d1E0f00112233445566778899AaBbCcDdEeFf',
        hex: 'f0e1d2c3b4a5968778695a4b3c2d1e0f00112233445566778899aabbccddeeff',
      },
      { name: 'spaces', input: KEYS.k1.match(/.{4}/g).join(' '), hex: KEYS.k1 },
      { name: 'dashes', input: KEYS.k1.match(/.{8}/g).join('-'), hex: KEYS.k1 },
      { name: 'tab', input: `${KEYS.k1.slice(0, 32)}\t${KEYS.k1.slice(32)}`, hex: KEYS.k1 },
      { name: 'crlf', input: `${KEYS.k1.slice(0, 32)}\r\n${KEYS.k1.slice(32)}`, hex: KEYS.k1 },
      { name: 'trailing-newline', input: `${KEYS.k1}\n`, hex: KEYS.k1 },
      { name: 'surrounding-spaces', input: `  ${KEYS.k0}  `, hex: KEYS.k0 },
      { name: 'mixed-separators', input: ` ${KEYS.k1.match(/.{16}/g).join(' - ')}\r\n`, hex: KEYS.k1 },
    ],
    invalid: [
      { name: '63-digits', input: KEYS.k1.slice(0, 63), hex: null },
      { name: '65-digits', input: `${KEYS.k1}0`, hex: null },
      { name: 'nbsp', input: withChar(KEYS.k1, 10, ' '), hex: null },
      { name: 'nbsp-separator', input: KEYS.k1.match(/.{32}/g).join(' '), hex: null },
      { name: 'fullwidth-digit', input: withChar(KEYS.k1, 0, '０'), hex: null },
      { name: 'non-hex-letter', input: withChar(KEYS.k1, 20, 'g'), hex: null },
      { name: '0x-prefix', input: `0x${KEYS.k1}`, hex: null },
      { name: 'empty', input: '', hex: null },
      { name: 'whitespace-only', input: ' \t\r\n', hex: null },
    ],
  },
  budgets: BUDGETS,
  valid,
  invalid,
  errorOrder: ERROR_ORDER,
  errorMessages,
};

const text = `${JSON.stringify(doc, null, 2)}\n`;

if (process.argv.includes('--check')) {
  let current = null;
  try {
    current = readFileSync(OUT);
  } catch {
    // missing file: falls through to the failure below
  }
  if (current === null || !current.equals(Buffer.from(text, 'utf8'))) {
    console.error('crypto-v1.json is out of date or was edited: it differs from the generator output');
    process.exit(1);
  }
  console.log(`crypto-v1.json is up to date (${valid.length} valid, ${invalid.length} invalid vectors)`);
} else {
  writeFileSync(OUT, text);
  console.log(`wrote crypto-v1.json (${valid.length} valid, ${invalid.length} invalid vectors)`);
}
