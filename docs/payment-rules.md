# Payment rules and rejection reasons

This page explains, in plain words, every rule the bank applies to an offline
payment and every reason a payment can end up REJECTED or FAILED. The AI
assistant searches this page (RAG) when it explains a payment, so each
section answers one question on its own.

## How an offline payment travels

1. The sender's phone has no internet. It builds the payment (sender, receiver,
   amount, a hash of the UPI PIN, the time it was signed and a random nonce),
   encrypts it with the bank's public key (RSA-OAEP + AES-256-GCM) and gives
   the encrypted packet to nearby phones over Bluetooth.
2. Phones pass the packet on (gossip). Each hop adds one to the hop count. A
   packet stops spreading when its TTL (time to live) reaches zero.
3. A phone that gets internet (a bridge) uploads every packet it carries to the
   bank. Only the bank can decrypt a packet; the phones that carry it cannot
   read or change it.
4. The bank answers ACCEPTED straight away and a settlement worker settles the
   payment from the RabbitMQ queue a moment later.

## Payment statuses

- RECEIVED: the bank has the encrypted packet and has claimed it, so a second
  copy of the same packet is ignored.
- DECRYPTED: the packet opened correctly and its fields are well formed.
- SETTLED: money moved. The sender's balance went down and the receiver's
  went up, in one database transaction.
- REJECTED: the payment was valid to read but broke a business rule (for
  example not enough money or a wrong PIN). No money moved.
- FAILED: the packet could not be processed at all (it would not decrypt, a
  field was malformed, it was too old, or it was abandoned). No money moved.

A status only moves forward: RECEIVED → DECRYPTED → SETTLED or REJECTED, and
any of the first two → FAILED. A SETTLED payment can never become REJECTED.
Every move is recorded with its reason and time in the payment's history.

## Why was my payment rejected? (business rules)

The settlement worker checks these rules in this order and stops at the first
one that fails:

- unknown_sender: the sender's UPI ID (VPA) does not exist at the bank.
- pin_locked: the sender's UPI PIN is locked after too many wrong tries. No
  payment from that account settles until an admin unlocks the PIN.
- invalid_pin: the UPI PIN in the payment was wrong. The account allows 3
  wrong PINs in a row; a correct PIN resets the count.
- invalid_pin_now_locked: the PIN was wrong and this was the 3rd wrong try in
  a row, so the PIN is now locked. An admin must unlock it.
- unknown_receiver: the receiver's UPI ID does not exist at the bank.
- self_transfer: the sender and receiver are the same account.
- invalid_amount: the amount was zero or negative.
- amount_exceeds_limit: the amount was more than ₹1,00,000 (100000), the
  limit for one offline payment.
- insufficient_funds: the sender's balance was lower than the amount at the
  moment the payment was settled. Payments are settled in the order they reach
  the bank, so an earlier payment may already have used the money.

## Why did my payment fail? (packet problems)

- decryption_failed: the packet could not be decrypted, or its AES-GCM tag did
  not match. This means it was damaged or tampered with on the way. Changing
  even one byte of an encrypted packet makes it fail here.
- malformed_sender_vpa, malformed_receiver_vpa, malformed_amount,
  malformed_pin, missing_signed_at, missing_nonce, missing_instruction: the
  packet decrypted but a field was missing or in the wrong format.
- stale_packet: the payment was signed more than 24 hours (86400 seconds)
  before it reached the bank. Old packets are refused so a captured packet
  cannot be replayed later.
- future_dated: the signing time is more than 5 minutes in the future, which
  means the phone's clock is wrong or the packet was forged.
- abandoned: the payment was stuck in RECEIVED or DECRYPTED for more than 15
  minutes without being queued (for example a server crashed mid-way). A
  background job closes such payments so they never settle twice.
- internal_error: an unexpected server error. The payment did not settle and
  the bridge can upload it again.

## Duplicates and replays

The same payment often reaches the bank several times, because many phones
carry a copy. The bank identifies a packet by the SHA-256 hash of its
ciphertext. The first upload claims the hash in Redis (and the database keeps
it as a unique key), and every later copy is answered as a duplicate and
ignored. A payment can therefore never be charged twice, even if two bridges
upload it at the same moment or the server restarts.

## PIN lock and unlock

After 3 wrong UPI PINs in a row the account's PIN is locked. While it is
locked, every payment from that account is REJECTED with pin_locked, even if
it carries the right PIN. Only an ADMIN can unlock it, from the dashboard or
with POST /api/admin/accounts/{vpa}/unlock-pin. The PIN itself is never stored;
the bank keeps only a BCrypt hash.

## Who can see what

- A USER sees their own account and only the payments they sent or received.
  Asking for someone else's payment returns 404, as if it did not exist.
- An ADMIN sees every account and payment, queue and system statistics, and
  can unlock PINs.
- The AI assistant uses the logged-in person's own token for every lookup, so
  it can never see more than that person could see in the dashboard.

## Limits

- One offline payment: at most ₹1,00,000.
- A packet is accepted for 24 hours after it was signed.
- Logins: 5 per minute per username. Uploads: 60 per minute per user.
  Other API calls: 300 per minute per user. AI questions: 10 per minute per user.
- The gateway also limits each IP address, and the AI routes more strictly,
  because answering with a language model is slow and costly.
