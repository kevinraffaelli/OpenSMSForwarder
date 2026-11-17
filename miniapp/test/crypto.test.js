// Mini App crypto.js against the shared v1 vectors (Specification §12.5).
// Run: node --test miniapp/test/*.test.js
// Test names are vector names; nothing here prints keys or plaintext.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

import {
  ERROR_CODES,
  ERROR_MESSAGES,
  PayloadError,
  decodePayload,
  decryptPayload,
  importDecryptKey,
  keyIdOfHex,
  parseKeyHex,
} from '../crypto.js';

const vectors = JSON.parse(readFileSync(new URL('../../testvectors/crypto-v1.json', import.meta.url), 'utf8'));
const keyHex = (name) => vectors.keys[name].hex;

const fromHex = (hex) => Uint8Array.from(hex.match(/../g) ?? [], (h) => parseInt(h, 16));

/** Resolves to the PayloadError code for `m` under `name`'s key, or null if it opens. */
async function openCode(m, name) {
  try {
    const decoded = decodePayload(m);
    const { key, keyId } = await importDecryptKey(keyHex(name));
    await decryptPayload(key, keyId, decoded);
    return null;
  } catch (e) {
    if (e instanceof PayloadError) return e.code;
    throw e;
  }
}

test('vector file is loaded', () => {
  assert.ok(vectors.valid.length >= 10);
  assert.ok(vectors.invalid.length >= 20);
});

test('keyParsing: valid inputs', async (t) => {
  for (const c of vectors.keyParsing.valid) {
    await t.test(c.name, () => assert.ok(parseKeyHex(c.input) === c.hex, 'wrong stored form'));
  }
});

test('keyParsing: invalid inputs', async (t) => {
  for (const c of vectors.keyParsing.invalid) {
    await t.test(c.name, () => {
      assert.equal(c.hex, null);
      assert.equal(parseKeyHex(c.input), null);
    });
  }
  for (const bad of [undefined, null, 42, {}]) assert.equal(parseKeyHex(bad), null);
});

test('key IDs match the anchors', async () => {
  assert.equal(await keyIdOfHex(keyHex('k0')), '66687aad');
  assert.equal(await keyIdOfHex(keyHex('k1')), '630dcd29');
  for (const [name, k] of Object.entries(vectors.keys)) {
    assert.equal(await keyIdOfHex(k.hex), k.id, name);
    assert.equal((await importDecryptKey(k.hex)).keyId, k.id, name);
  }
});

test('valid vectors decrypt to their plaintext', async (t) => {
  for (const v of vectors.valid) {
    await t.test(v.name, async () => {
      const decoded = decodePayload(v.payload);
      assert.equal(decoded.version, 1);
      assert.equal(decoded.part, v.part);
      assert.equal(decoded.parts, v.parts);
      assert.equal(decoded.keyId, vectors.keys[v.key].id);
      assert.deepEqual(decoded.header, fromHex(v.headerHex));
      assert.deepEqual(decoded.nonce, fromHex(v.nonceHex));
      assert.equal(decoded.sealed.length, v.paddedLength + 16);
      const { key, keyId } = await importDecryptKey(keyHex(v.key));
      const text = await decryptPayload(key, keyId, decoded);
      assert.ok(text === v.plaintext, 'plaintext differs');
    });
  }
});

test('invalid vectors give their error code', async (t) => {
  const seen = new Set();
  for (const v of vectors.invalid) {
    await t.test(v.name, async () => {
      assert.equal(await openCode(v.payload, v.key), v.error);
      seen.add(v.error);
    });
  }
  assert.deepEqual([...seen].sort(), [...ERROR_CODES].sort());
});

test('a missing m is badBase64', () => {
  for (const m of [undefined, null, '', 123]) {
    assert.throws(() => decodePayload(m), (e) => e instanceof PayloadError && e.code === 'badBase64');
  }
});

test('imported key is non-extractable and decrypt-only', async () => {
  const { key } = await importDecryptKey(keyHex('k1'));
  assert.equal(key.extractable, false);
  assert.deepEqual(key.usages, ['decrypt']);
  assert.equal(key.algorithm.name, 'AES-GCM');
  assert.equal(key.algorithm.length, 256);
  await assert.rejects(globalThis.crypto.subtle.exportKey('raw', key));
});

test('importDecryptKey rejects anything but the stored form', async () => {
  for (const bad of [keyHex('k1').toUpperCase(), keyHex('k1').slice(1), `${keyHex('k1')} `, '', undefined]) {
    await assert.rejects(importDecryptKey(bad), (e) => !String(e.message).includes(keyHex('k1')));
  }
});

test('error codes and messages match the vectors', () => {
  assert.deepEqual([...ERROR_CODES], vectors.errorOrder);
  assert.deepEqual({ ...ERROR_MESSAGES }, vectors.errorMessages);
  for (const code of ERROR_CODES) {
    const e = new PayloadError(code);
    assert.equal(e.code, code);
    assert.equal(e.message, code);
  }
});

test('crypto.js uses no Node-only APIs or lenient decoders', () => {
  const src = readFileSync(new URL('../crypto.js', import.meta.url), 'utf8');
  for (const banned of [/node:/, /\bBuffer\b/, /\brequire\s*\(/, /\bprocess\./, /\batob\b|\bbtoa\b|URLSearchParams/]) {
    assert.doesNotMatch(src, banned);
  }
});
