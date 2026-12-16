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
import org.springframework.transaction.annotation.Transactional;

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
 * together or not at all. The @Version columns on Account and Transaction give
 * optimistic locking: if anything else changed those rows in the meantime,
 * the commit fails instead of silently overwriting a balance.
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

    public SettlementService(AccountRepository accounts, TransactionRepository transactions,
                             PasswordEncoder passwordEncoder, AccountService accountService,
                             SecurityProperties securityProperties) {
        this.accounts = accounts;
        this.transactions = transactions;
        this.passwordEncoder = passwordEncoder;
        this.accountService = accountService;
        this.maxPinAttempts = securityProperties.maxPinAttempts();
    }

    /**
     * @param pinHash SHA-256-hex of the PIN, taken from the decrypted packet.
     *                It is checked here and never stored.
     * @return the transaction in its final state: SETTLED or REJECTED.
     */
    @Transactional
    public Transaction settle(long txId, String pinHash) {
        Transaction tx = transactions.findById(txId)
                .orElseThrow(() -> new IllegalStateException("Transaction " + txId + " not found"));

        Optional<Account> sender = accounts.findById(tx.getSenderVpa());
        Optional<Account> receiver = accounts.findById(tx.getReceiverVpa());
        BigDecimal amount = tx.getAmount();

        String rejection = null;
        if (sender.isEmpty()) {
            rejection = "unknown_sender";
        } else if (sender.get().isPinLocked()) {
            rejection = "pin_locked";
        } else if (!pinMatches(sender.get(), pinHash)) {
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

    private boolean pinMatches(Account account, String pinHash) {
        return pinHash != null && passwordEncoder.matches(pinHash, account.getPinHash());
    }
}
