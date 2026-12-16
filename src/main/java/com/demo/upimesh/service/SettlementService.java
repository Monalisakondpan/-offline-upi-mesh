package com.demo.upimesh.service;

import com.demo.upimesh.model.Account;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.Transaction;
import com.demo.upimesh.model.TransactionRepository;
import com.demo.upimesh.model.TransactionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * Moves the money for a DECRYPTED transaction, or rejects it.
 *
 * Runs in one database transaction: the debit, the credit and the
 * DECRYPTED -> SETTLED transition are committed together or not at all.
 * The @Version columns on Account and Transaction give optimistic locking:
 * if anything else changed those rows in the meantime, the commit fails
 * instead of silently overwriting a balance.
 */
@Service
public class SettlementService {

    /** UPI's per-transaction limit (₹1,00,000). */
    static final BigDecimal MAX_AMOUNT = new BigDecimal("100000.00");

    private static final Logger log = LoggerFactory.getLogger(SettlementService.class);

    private final AccountRepository accounts;
    private final TransactionRepository transactions;

    public SettlementService(AccountRepository accounts, TransactionRepository transactions) {
        this.accounts = accounts;
        this.transactions = transactions;
    }

    /** @return the transaction in its final state: SETTLED or REJECTED. */
    @Transactional
    public Transaction settle(long txId) {
        Transaction tx = transactions.findById(txId)
                .orElseThrow(() -> new IllegalStateException("Transaction " + txId + " not found"));

        Optional<Account> sender = accounts.findById(tx.getSenderVpa());
        Optional<Account> receiver = accounts.findById(tx.getReceiverVpa());
        BigDecimal amount = tx.getAmount();

        String rejection = null;
        if (sender.isEmpty()) {
            rejection = "unknown_sender";
        } else if (receiver.isEmpty()) {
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

        if (rejection != null) {
            tx.transitionTo(TransactionStatus.REJECTED, rejection);
            log.warn("REJECTED tx {} ({}): {} -> {} ₹{}",
                    tx.getId(), rejection, tx.getSenderVpa(), tx.getReceiverVpa(), amount);
            return tx;
        }

        Account from = sender.get();
        Account to = receiver.get();
        from.setBalance(from.getBalance().subtract(amount));
        to.setBalance(to.getBalance().add(amount));
        tx.transitionTo(TransactionStatus.SETTLED, null);

        log.info("SETTLED tx {}: ₹{} from {} to {} (bridge={}, hops={})",
                tx.getId(), amount, from.getVpa(), to.getVpa(), tx.getBridgeNodeId(), tx.getHopCount());
        return tx;
    }
}
