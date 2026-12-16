// k6 load test: thousands of "phones" encrypting payments and bridges uploading them.
//
// Each iteration does what a real phone + bridge do:
//   1. build a PaymentInstruction (fresh nonce, PIN hash, timestamp)
//   2. encrypt it with the server's public key: AES-256-GCM payload, RSA-OAEP-SHA256 key
//      (the exact packet format of HybridCryptoService)
//   3. POST it to /api/bridge/ingest; ~10% are uploaded a second time by another
//      bridge to exercise the duplicate check under load
// A second scenario reads balances and history like the dashboard does.
//
// Run (see docs/load-testing.md):
//   docker run --rm --network upi_without_internet-main_default -v "$PWD/loadtest:/scripts" \
//     grafana/k6:1.4.2 run -e BASE_URL=http://app:8080 /scripts/payments.js
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';
import encoding from 'k6/encoding';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const RATE = Number(__ENV.RATE || 20);          // payments per second
const DURATION = __ENV.DURATION || '1m';
const PIN_1234_SHA256 = '03ac674216f3e15c761ee1a5e255f067953623c8b388b4459e13f978d7c846f4';
const USERS = ['alice', 'bob', 'carol', 'dave'];

const outcomes = {
  SETTLED: new Counter('payments_settled'),
  REJECTED: new Counter('payments_rejected'),
  DUPLICATE_DROPPED: new Counter('payments_duplicate_dropped'),
  INVALID: new Counter('payments_invalid'),
  ERROR: new Counter('payments_error'),
};

export const options = {
  scenarios: {
    payments: {
      executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: 20, maxVUs: 100, exec: 'pay',
    },
    dashboard_readers: {
      executor: 'constant-vus', vus: 5, duration: DURATION, exec: 'read',
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{endpoint:ingest}': ['p(95)<300'],
    'http_req_duration{endpoint:read}': ['p(95)<200'],
    checks: ['rate>0.99'],
    payments_error: ['count==0'],
    payments_invalid: ['count==0'],
    payments_settled: ['count>0'],   // a run that sends nothing must not pass
  },
};

export function setup() {
  const tokens = {};
  for (const u of USERS) {
    const res = http.post(`${BASE}/api/auth/login`, JSON.stringify({ username: u, password: 'demo1234' }),
      { headers: { 'Content-Type': 'application/json' } });
    if (res.status !== 200) throw new Error(`login ${u} failed: ${res.status} ${res.body}`);
    tokens[u] = res.json('accessToken');
  }
  const key = http.get(`${BASE}/api/server-key`).json('publicKey');
  return { tokens, key };
}

let rsaKey; // imported once per VU

// k6 has no TextEncoder; the payload is JSON, so a UTF-8 encoder is enough.
function utf8(str) {
  const bin = unescape(encodeURIComponent(str));
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

async function encryptPacket(instruction, spkiB64) {
  if (!rsaKey) {
    rsaKey = await crypto.subtle.importKey('spki', encoding.b64decode(spkiB64), { name: 'RSA-OAEP', hash: 'SHA-256' },
      false, ['encrypt']);
  }
  const aesKey = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, true, ['encrypt']);
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const body = utf8(JSON.stringify(instruction));
  const sealed = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv, tagLength: 128 }, aesKey, body));
  const rawKey = await crypto.subtle.exportKey('raw', aesKey);
  const wrapped = new Uint8Array(await crypto.subtle.encrypt({ name: 'RSA-OAEP' }, rsaKey, rawKey));

  const out = new Uint8Array(wrapped.length + iv.length + sealed.length);
  out.set(wrapped, 0); out.set(iv, wrapped.length); out.set(sealed, wrapped.length + iv.length);
  return encoding.b64encode(out.buffer, 'std');
}

export async function pay(data) {
  // Money goes round in a ring (alice→bob→carol→dave→alice), ₹1 each, so balances never run dry.
  const i = Math.floor(Math.random() * USERS.length);
  const sender = USERS[i], receiver = USERS[(i + 1) % USERS.length];
  const ciphertext = await encryptPacket({
    senderVpa: `${sender}@demo`, receiverVpa: `${receiver}@demo`, amount: 1.00,
    pinHash: PIN_1234_SHA256, nonce: crypto.randomUUID(), signedAt: Date.now(),
  }, data.key);
  const packet = JSON.stringify({ packetId: crypto.randomUUID(), ttl: 5, createdAt: Date.now(), ciphertext });

  const bridges = Math.random() < 0.1 ? 2 : 1;      // some packets arrive via two bridges
  for (let b = 0; b < bridges; b++) {
    const bridgeUser = USERS[(i + 2 + b) % USERS.length];   // a stranger's phone uploads it
    const res = http.post(`${BASE}/api/bridge/ingest`, packet, {
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${data.tokens[bridgeUser]}`,
                 'X-Bridge-Node-Id': `k6-${bridgeUser}-${b}`, 'X-Hop-Count': '3' },
      tags: { endpoint: 'ingest' },
    });
    const outcome = res.status === 200 ? res.json('outcome') : 'ERROR';
    (outcomes[outcome] || outcomes.ERROR).add(1);
    check(res, {
      'ingest 200': (r) => r.status === 200,
      'first upload settles': () => b > 0 || outcome === 'SETTLED',
      'second upload is a duplicate': () => b === 0 || outcome === 'DUPLICATE_DROPPED',
    });
  }
}

export function read(data) {
  const user = USERS[__VU % USERS.length];
  const params = { headers: { Authorization: `Bearer ${data.tokens[user]}` }, tags: { endpoint: 'read' } };
  const res = http.batch([
    ['GET', `${BASE}/api/me`, null, params],
    ['GET', `${BASE}/api/transactions`, null, params],
  ]);
  check(res[0], { 'me 200': (r) => r.status === 200 });
  check(res[1], { 'transactions 200': (r) => r.status === 200 });
  sleep(1);   // a person looking at the dashboard, not a tight loop
}
