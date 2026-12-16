package com.demo.upimesh.service;

import com.demo.upimesh.model.PaymentInstruction;
import com.demo.upimesh.model.Transaction;
import com.demo.upimesh.model.TransactionRepository;
import com.demo.upimesh.model.TransactionStatus;
import com.demo.upimesh.model.TransactionView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * Persists every state change of a transaction. Each method is its own short
 * database transaction, so progress survives a crash part-way through the
 * pipeline and can be resumed on the next delivery of the same packet.
 */
@Service
public class LedgerService {

    private final TransactionRepository transactions;

    public LedgerService(TransactionRepository transactions) {
        this.transactions = transactions;
    }

    /**
     * Start processing a packet, or pick up where an earlier attempt stopped.
     *
     * @return the transaction id to continue with, or empty if this packet
     *         already reached a final state (it is a duplicate / replay).
     * @throws org.springframework.dao.DataIntegrityViolationException if another
     *         server instance inserted the same packet at the same moment.
     */
    @Transactional
    public Optional<Long> openOrResume(String packetHash, String bridgeNodeId, int hopCount) {
        Optional<Transaction> existing = transactions.findByPacketHash(packetHash);
        if (existing.isPresent()) {
            Transaction tx = existing.get();
            return tx.getStatus().isFinal() ? Optional.empty() : Optional.of(tx.getId());
        }
        Transaction created = transactions.saveAndFlush(
                Transaction.received(packetHash, bridgeNodeId, hopCount));
        return Optional.of(created.getId());
    }

    /** RECEIVED -> DECRYPTED. A no-op if a previous attempt already got this far. */
    @Transactional
    public void markDecrypted(long txId, PaymentInstruction instruction) {
        Transaction tx = load(txId);
        if (tx.getStatus() == TransactionStatus.RECEIVED) {
            tx.markDecrypted(instruction);
        }
    }

    @Transactional
    public void markFailed(long txId, String reason) {
        load(txId).transitionTo(TransactionStatus.FAILED, reason);
    }

    @Transactional(readOnly = true)
    public List<TransactionView> recent() {
        return transactions.findTop20ByOrderByIdDesc().stream().map(TransactionView::from).toList();
    }

    /** A user's latest 20 transactions, sent or received. */
    @Transactional(readOnly = true)
    public List<TransactionView> recentFor(String vpa) {
        return transactions.findLatestInvolving(vpa).stream().map(TransactionView::from).toList();
    }

    /** Has this packet reached the backend (in any state)? */
    @Transactional(readOnly = true)
    public boolean isRecorded(String packetHash) {
        return transactions.existsByPacketHash(packetHash);
    }

    @Transactional(readOnly = true)
    public Optional<TransactionView> find(long txId) {
        return transactions.findById(txId).map(TransactionView::from);
    }

    private Transaction load(long txId) {
        return transactions.findById(txId)
                .orElseThrow(() -> new IllegalStateException("Transaction " + txId + " not found"));
    }
}
