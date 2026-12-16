package com.demo.upimesh.service;

import com.demo.upimesh.model.Account;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.Transaction;
import com.demo.upimesh.model.TransactionRepository;
import com.demo.upimesh.model.TransactionStatus;
import com.demo.upimesh.security.SecurityProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * Moves the money for a DECRYPTED transaction, or rejects it.
 *
 * Checks, in order: sender exists, sender's PIN is not locked, PIN is correct,
 * receiver exists, not a self-transfer, amount positive and within the UPI
 * limit, enough balance.
 *
 * Runs in one database transaction: the debit, the credit, the PIN-attempt
 * counter and the DECRYPTED -> SETTLED/REJECTED transition are committed
 * together or not at all.
 *
 * Locking: both account rows are locked with SELECT ... FOR UPDATE before any
 * check, always in alphabetical VPA order. Payments touching the same account
 * therefore wait their turn instead of failing, and two opposite payments
 * (A->B and B->A) cannot deadlock, because both lock A first. Under load
 * (docs/load-testing.md) optimistic locking alone lost ~15% of payments to
 * exhausted retries on "hot" accounts. The @Version columns stay as a
 * last line of defence against lost updates.
 *
 * The PIN is checked with BCrypt (deliberately slow, ~60 ms) BEFORE the
 * transaction starts, so no row lock or database connection is held while it
 * runs. With the check inside the lock, four busy accounts capped the whole
 * system at ~25 payments/s.
 */
@Service
public class SettlementService {

    /** UPI's per-transaction limit (₹1,00,000). */
    static final BigDecimal MAX_AMOUNT = new BigDecimal("100000.00");

    private static final Logger log = LoggerFactory.getLogger(SettlementService.class);

    private final AccountRepository accounts;
    private final TransactionRepository transactions;
    private final PasswordEncoder passwordEncoder;
    private final AccountService accountService;
    private final int maxPinAttempts;
    private final TransactionTemplate inTransaction;

    public SettlementService(AccountRepository accounts, TransactionRepository transactions,
                             PasswordEncoder passwordEncoder, AccountService accountService,
                             SecurityProperties securityProperties,
                             PlatformTransactionManager transactionManager) {
        this.accounts = accounts;
        this.transactions = transactions;
        this.passwordEncoder = passwordEncoder;
        this.accountService = accountService;
        this.maxPinAttempts = securityProperties.maxPinAttempts();
        this.inTransaction = new TransactionTemplate(transactionManager);
    }

    /**
     * @param pinHash SHA-256-hex of the PIN, taken from the decrypted packet.
     *                It is checked here and never stored.
     * @return the transaction in its final state: SETTLED or REJECTED.
     */
    public Transaction settle(long txId, String pinHash) {
        // 1. Slow part, no transaction: is the PIN right? (Lockout state is re-read under the lock.)
        String senderVpa = transactions.findById(txId)
                .orElseThrow(() -> new IllegalStateException("Transaction " + txId + " not found"))
                .getSenderVpa();
        boolean pinOk = pinHash != null && accounts.findPinHash(senderVpa)
                .map(stored -> passwordEncoder.matches(pinHash, stored))
                .orElse(false);

        // 2. Fast part: lock the two accounts, check, move the money, commit.
        return inTransaction.execute(status -> settleLocked(txId, pinOk));
    }

    private Transaction settleLocked(long txId, boolean pinOk) {
        // Lock the transaction row first: a queue message delivered twice is settled once.
        Transaction tx = transactions.lockById(txId)
                .orElseThrow(() -> new IllegalStateException("Transaction " + txId + " not found"));
        if (tx.getStatus().isFinal()) {
            log.info("tx {} already {}; duplicate delivery ignored", txId, tx.getStatus());
            return tx;
        }

        Optional<Account> sender;
        Optional<Account> receiver;
        if (tx.getSenderVpa().compareTo(tx.getReceiverVpa()) <= 0) {
            sender = accounts.lockByVpa(tx.getSenderVpa());
            receiver = accounts.lockByVpa(tx.getReceiverVpa());
        } else {
            receiver = accounts.lockByVpa(tx.getReceiverVpa());
            sender = accounts.lockByVpa(tx.getSenderVpa());
        }
        BigDecimal amount = tx.getAmount();

        String rejection = null;
        if (sender.isEmpty()) {
            rejection = "unknown_sender";
        } else if (sender.get().isPinLocked()) {
            rejection = "pin_locked";
        } else if (!pinOk) {
            sender.get().recordWrongPin(maxPinAttempts);
            rejection = sender.get().isPinLocked() ? "invalid_pin_now_locked" : "invalid_pin";
        } else if (receiver.isEmpty()) {
            sender.get().recordCorrectPin();
            rejection = "unknown_receiver";
        } else if (tx.getSenderVpa().equals(tx.getReceiverVpa())) {
            rejection = "self_transfer";
        } else if (amount.signum() <= 0) {
            rejection = "invalid_amount";
        } else if (amount.compareTo(MAX_AMOUNT) > 0) {
            rejection = "amount_exceeds_limit";
        } else if (sender.get().getBalance().compareTo(amount) < 0) {
            rejection = "insufficient_funds";
        }

        // Balances or PIN counters may change below: refresh cached accounts after commit.
        accountService.evictAfterCommit(tx.getSenderVpa(), tx.getReceiverVpa());

        if (rejection != null) {
            tx.transitionTo(TransactionStatus.REJECTED, rejection);
            log.warn("REJECTED tx {} ({}): {} -> {} ₹{}",
                    tx.getId(), rejection, tx.getSenderVpa(), tx.getReceiverVpa(), amount);
            return tx;
        }

        Account from = sender.get();
        Account to = receiver.get();
        from.recordCorrectPin();
        from.debit(amount);
        to.credit(amount);
        tx.transitionTo(TransactionStatus.SETTLED, null);

        log.info("SETTLED tx {}: ₹{} from {} to {} (bridge={}, hops={})",
                tx.getId(), amount, from.getVpa(), to.getVpa(), tx.getBridgeNodeId(), tx.getHopCount());
        return tx;
    }
}
