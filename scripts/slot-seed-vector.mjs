// Makes app/src/test/resources/keyring/slot-seed-vector.json with the web's own envelope code, so
// the phone is tested against what the browser writes. Every input is a fixed test value.
// usage: node scripts/slot-seed-vector.mjs <KyCalendar>/web/src/ky-ui/keyring.js > <vector.json>
import { readFileSync } from 'node:fs';

// Imported as text: the web's package.json, not the file name, marks it as a module.
const source = readFileSync(process.argv[2], 'utf8');
const { sealEnvelope } = await import('data:text/javascript;base64,' + Buffer.from(source).toString('base64'));

const range = (from, length) => Uint8Array.from({ length }, (_, i) => (from + i) & 0xff);
const hex = bytes => Buffer.from(bytes).toString('hex');

const subkey = range(0x11, 32);
const nonce = range(0x50, 12);
// web/src/calendarAccount.ts: version 2, four 32-byte seeds, then a 32-byte identity fingerprint.
const payload = Uint8Array.from([2, ...range(0x01, 128), ...range(0xa0, 32)]);
const ctx = { app: 'kycalendar', orgId: 'org-krotri-1', userId: 'usr-alice', purpose: 'slot-seed', keyVersion: 1 };

const kek = await crypto.subtle.importKey('raw', subkey, 'HKDF', false, ['deriveKey', 'deriveBits']);
crypto.getRandomValues = out => { out.set(nonce); return out; }; // the only random input
const envelope = await sealEnvelope(kek, ctx, payload);

console.log(JSON.stringify({
  source: "KyCalendar web/src/ky-ui/keyring.js sealEnvelope, called as web/src/calendarAccount.ts does",
  app: ctx.app, org_id: ctx.orgId, user_id: ctx.userId, purpose: ctx.purpose, key_version: ctx.keyVersion,
  subkey_hex: hex(subkey), plaintext_hex: hex(payload), envelope_hex: hex(envelope),
}, null, 2));
