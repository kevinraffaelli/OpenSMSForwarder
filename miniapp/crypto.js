// SMS Forwarder Mini App: decryption core (Specification §12, §13.1).
//
// Pure functions that run unchanged in the browser and in Node >= 20 (for
// the tests in miniapp/test/). They use only globalThis.crypto.subtle,
// TextDecoder and typed arrays. They never log, and never put key material
// or plaintext into an error.
//
// Errors are PayloadError(code). The codes and the order they are checked in
// are fixed by Specification §12.5 and testvectors/crypto-v1.json:
//   decodePayload:  1 badBase64, 2 unknownVersion, 3 tooShort, 4 badPart
//   decryptPayload: 5 keyMismatch, 6 authFailed, 7 badPadding, 8 badUtf8

const VERSION = 0x01;
const HEADER = 7;
const NONCE = 12;
const TAG = 16;
const OVERHEAD = HEADER + NONCE + TAG; // 35 (Specification §12.2)
const MAX_PARTS = 3;

/** The error codes in check order (Specification §12.5). */
export const ERROR_CODES = Object.freeze([
  'badBase64',
  'unknownVersion',
  'tooShort',
  'badPart',
  'keyMismatch',
  'authFailed',
  'badPadding',
  'badUtf8',
]);

const INCOMPLETE = 'This message link is incomplete';
const DAMAGED = "Can't decrypt: this message is damaged or was altered";

/**
 * Error code → the message the page shows (Specification §13.4). The page
 * replaces `{keyId}` with the payload's key ID; a missing `m` uses the
 * badBase64 message.
 */
export const ERROR_MESSAGES = Object.freeze({
  badBase64: INCOMPLETE,
  unknownVersion: 'Made by a newer SMS Forwarder: update the Mini App',
  tooShort: INCOMPLETE,
  badPart: DAMAGED,
  keyMismatch: 'No key for ID {keyId} on this phone',
  authFailed: DAMAGED,
  badPadding: DAMAGED,
  badUtf8: DAMAGED,
});

/** A payload that can't be opened. `code` is one of ERROR_CODES. */
export class PayloadError extends Error {
  constructor(code) {
    super(code);
    this.name = 'PayloadError';
    this.code = code;
  }
}

// ---- Hex ---------------------------------------------------------------------

const HEX_DIGITS = '0123456789abcdef';

function toHex(bytes) {
  let s = '';
  for (const b of bytes) s += HEX_DIGITS[b >> 4] + HEX_DIGITS[b & 0x0f];
  return s;
}

/** 64 lowercase hex digits (already validated) → 32 bytes. */
function hexToBytes(hex) {
  const out = new Uint8Array(hex.length / 2);
  for (let i = 0; i < out.length; i += 1) {
    out[i] = (HEX_DIGITS.indexOf(hex[2 * i]) << 4) | HEX_DIGITS.indexOf(hex[2 * i + 1]);
  }
  return out;
}

const STORED_KEY = /^[0-9a-f]{64}$/;

// ---- Keys (Specification §12.1) ----------------------------------------------

/**
 * Parses a key typed by the owner: ASCII space, tab, CR, LF and '-' are
 * ignored, case doesn't matter, and exactly 64 ASCII hex digits must remain.
 * Returns the stored form (64 lowercase hex digits), or null.
 */
export function parseKeyHex(input) {
  if (typeof input !== 'string') return null;
  const digits = input.replace(/[ \t\r\n-]/g, '');
  if (!/^[0-9a-fA-F]{64}$/.test(digits)) return null;
  return digits.toLowerCase();
}

async function keyIdOfBytes(bytes) {
  const digest = new Uint8Array(await globalThis.crypto.subtle.digest('SHA-256', bytes));
  return toHex(digest.subarray(0, 4));
}

/** The key ID: the first 4 bytes of SHA-256 over the 32 raw key bytes, as 8 hex digits. */
export async function keyIdOfHex(hex) {
  if (typeof hex !== 'string' || !STORED_KEY.test(hex)) throw new Error('invalid key');
  const bytes = hexToBytes(hex);
  try {
    return await keyIdOfBytes(bytes);
  } finally {
    bytes.fill(0);
  }
}

/**
 * Imports a stored key (64 lowercase hex digits) as a non-extractable AES-GCM
 * key that can only decrypt (Specification §12.5, §13.3). Resolves to
 * {key, keyId}, so the caller can drop the hex text. The raw bytes are zeroed
 * once the key is imported.
 */
export async function importDecryptKey(hex) {
  if (typeof hex !== 'string' || !STORED_KEY.test(hex)) throw new Error('invalid key');
  const bytes = hexToBytes(hex);
  try {
    const keyId = await keyIdOfBytes(bytes);
    const key = await globalThis.crypto.subtle.importKey('raw', bytes, 'AES-GCM', false, ['decrypt']);
    return { key, keyId };
  } finally {
    bytes.fill(0);
  }
}

// ---- base64url (RFC 4648 §5, no padding), strict ------------------------------

const B64URL = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';

/**
 * Strict decoder: only the base64url alphabet (no '='), length not ≡ 1 mod 4,
 * and the unused trailing bits must be zero. Written by hand because the
 * browser's built-in base64 decoding is lenient and Uint8Array.fromBase64
 * isn't available everywhere. Returns null
 * if the text isn't canonical base64url.
 */
function decodeBase64Url(text) {
  const n = text.length;
  if (n === 0 || n % 4 === 1) return null;
  const values = new Uint8Array(n);
  for (let i = 0; i < n; i += 1) {
    const v = B64URL.indexOf(text[i]);
    if (v < 0) return null;
    values[i] = v;
  }
  const tail = n % 4;
  if (tail === 2 && (values[n - 1] & 0x0f) !== 0) return null;
  if (tail === 3 && (values[n - 1] & 0x03) !== 0) return null;

  const out = new Uint8Array(Math.floor((n * 3) / 4));
  let o = 0;
  let i = 0;
  for (; i + 4 <= n; i += 4) {
    const w = (values[i] << 18) | (values[i + 1] << 12) | (values[i + 2] << 6) | values[i + 3];
    out[o++] = w >> 16;
    out[o++] = (w >> 8) & 0xff;
    out[o++] = w & 0xff;
  }
  if (tail === 2) {
    out[o++] = (values[i] << 2) | (values[i + 1] >> 4);
  } else if (tail === 3) {
    out[o++] = (values[i] << 2) | (values[i + 1] >> 4);
    out[o++] = ((values[i + 1] & 0x0f) << 4) | (values[i + 2] >> 2);
  }
  return out;
}

// ---- Payload (Specification §12.2) ------------------------------------------

/**
 * Checks 1–4: decodes the `m` value and validates its header before any
 * decryption (Specification §13.5). Returns
 * {version, keyId, part, parts, header, nonce, sealed}; header, nonce and
 * sealed (ciphertext ‖ tag) are views into the decoded bytes. Throws
 * PayloadError.
 */
export function decodePayload(m) {
  const bytes = typeof m === 'string' && /^[A-Za-z0-9_-]+$/.test(m) ? decodeBase64Url(m) : null;
  if (bytes === null) throw new PayloadError('badBase64');
  if (bytes[0] !== VERSION) throw new PayloadError('unknownVersion');
  if (bytes.length < OVERHEAD + 1) throw new PayloadError('tooShort');
  const part = bytes[5];
  const parts = bytes[6];
  if (!(part >= 1 && part <= parts && parts <= MAX_PARTS)) throw new PayloadError('badPart');
  return {
    version: bytes[0],
    keyId: toHex(bytes.subarray(1, 5)),
    part,
    parts,
    header: bytes.subarray(0, HEADER),
    nonce: bytes.subarray(HEADER, HEADER + NONCE),
    sealed: bytes.subarray(HEADER + NONCE),
  };
}

/**
 * Checks 5–8: decrypts a decoded payload with the key whose ID is `keyId`
 * (from importDecryptKey) and returns the plaintext string. Throws
 * PayloadError.
 */
export async function decryptPayload(key, keyId, decoded) {
  if (decoded.keyId !== keyId) throw new PayloadError('keyMismatch');
  let padded;
  try {
    // Views, never .buffer: that would pass the whole underlying memory.
    padded = new Uint8Array(
      await globalThis.crypto.subtle.decrypt(
        { name: 'AES-GCM', iv: decoded.nonce, additionalData: decoded.header, tagLength: TAG * 8 },
        key,
        decoded.sealed,
      ),
    );
  } catch (e) {
    if (e && e.name === 'OperationError') throw new PayloadError('authFailed');
    throw e;
  }
  try {
    // Padding: plaintext ‖ 0x80 ‖ 0x00… (Specification §12.2).
    let end = padded.length;
    while (end > 0 && padded[end - 1] === 0x00) end -= 1;
    if (end === 0 || padded[end - 1] !== 0x80) throw new PayloadError('badPadding');
    try {
      return new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(padded.subarray(0, end - 1));
    } catch {
      throw new PayloadError('badUtf8');
    }
  } finally {
    padded.fill(0);
  }
}
