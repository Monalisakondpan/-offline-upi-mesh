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
// Queue mode (default): uploads return 202 ACCEPTED and workers settle them from
// RabbitMQ. teardown() then waits for the queue to drain and takes the final
// outcomes from the ledger itself (GET /api/admin/stats, read from the database,
// so the answer is the same whichever replica serves it). The run only passes
// if every accepted payment really finished.
//
// Run (see docs/load-testing.md), through the gateway like every other client:
//   docker run --rm --network container:upimesh-gateway -v "$PWD/loadtest:/scripts:ro" \
//     grafana/k6:1.4.2 run -e BASE_URL=http://localhost:8080 /scripts/payments.js
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import encoding from 'k6/encoding';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const RATE = Number(__ENV.RATE || 20);          // payments per second
const DURATION = __ENV.DURATION || '1m';
const PIN_1234_SHA256 = '03ac674216f3e15c761ee1a5e255f067953623c8b388b4459e13f978d7c846f4';
const USERS = ['alice', 'bob', 'carol', 'dave'];
const DRAIN_TIMEOUT_S = Number(__ENV.DRAIN_TIMEOUT || 120);

const drainSeconds = new Trend('queue_drain_seconds');
const unfinished = new Counter('payments_unfinished_after_drain');
// Final outcomes according to the ledger, after the queue drained
const ledgerSettled = new Counter('ledger_settled');
const ledgerRejected = new Counter('ledger_rejected');
const ledgerFailed = new Counter('ledger_failed');

const outcomes = {
  ACCEPTED: new Counter('payments_accepted'),
  SETTLED: new Counter('payments_settled'),
  REJECTED: new Counter('payments_rejected'),
  DUPLICATE_DROPPED: new Counter('payments_duplicate_dropped'),
  INVALID: new Counter('payments_invalid'),
  ERROR: new Counter('payments_error'),
};

export const options = {
  // teardown waits for the queue to drain; give k6 room for that (its default is 60s)
  teardownTimeout: `${DRAIN_TIMEOUT_S + 30}s`,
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
    ledger_settled: ['count>0'],     // a run that settles nothing must not pass
    ledger_failed: ['count==0'],     // no tampered / stale packets in a clean run
    payments_unfinished_after_drain: ['count==0'],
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
  const admin = http.post(`${BASE}/api/auth/login`, JSON.stringify({ username: 'admin', password: 'admin1234' }),
    { headers: { 'Content-Type': 'application/json' } }).json('accessToken');
  return { tokens, key, admin, before: ledgerStats(admin) };
}

// Payments per state, from the database (any replica gives the same answer).
function ledgerStats(adminToken) {
  const res = http.get(`${BASE}/api/admin/stats`,
    { headers: { Authorization: `Bearer ${adminToken}` }, tags: { endpoint: 'stats' } });
  if (res.status !== 200) throw new Error(`stats failed: ${res.status}`);
  return res.json();
}

export function teardown(data) {
  const delta = (now, s) => now.byStatus[s] - data.before.byStatus[s];
  const start = Date.now();
  let now = ledgerStats(data.admin);
  const recorded = now.total - data.before.total;
  if (recorded === 0) return;
  // Compared with the start: payments already stuck before this run are not ours.
  while (now.inFlight > data.before.inFlight && (Date.now() - start) / 1000 < DRAIN_TIMEOUT_S) {
    sleep(0.5);
    now = ledgerStats(data.admin);
  }
  drainSeconds.add((Date.now() - start) / 1000);
  ledgerSettled.add(delta(now, 'SETTLED'));
  ledgerRejected.add(delta(now, 'REJECTED'));
  ledgerFailed.add(delta(now, 'FAILED'));
  unfinished.add(Math.max(0, now.inFlight - data.before.inFlight));
  console.log(`${recorded} payments recorded: ${delta(now, 'SETTLED')} settled, ${delta(now, 'REJECTED')} rejected, ` +
              `${delta(now, 'FAILED')} failed; queue drained ${((Date.now() - start) / 1000).toFixed(1)} s after the last upload`);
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
    const outcome = res.status === 200 || res.status === 202 ? res.json('outcome') : 'ERROR';
    (outcomes[outcome] || outcomes.ERROR).add(1);
    check(res, {
      'ingest 200/202': (r) => r.status === 200 || r.status === 202,
      'first upload accepted / settles': () => b > 0 || outcome === 'ACCEPTED' || outcome === 'SETTLED',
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
