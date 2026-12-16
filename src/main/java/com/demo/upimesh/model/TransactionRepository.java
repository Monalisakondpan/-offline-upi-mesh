package com.demo.upimesh.model;

import org.springframework.data.jpa.repository.JpaRepository;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface TransactionRepository extends JpaRepository<Transaction, Long> {
    List<Transaction> findTop20ByOrderByIdDesc();

    /**
     * SELECT ... FOR UPDATE on the transaction row: two workers that received
     * the same queue message (at-least-once delivery) settle it one after the
     * other, and the second one sees it is already final.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
    @Query("select t from Transaction t where t.id = :id")
    Optional<Transaction> lockById(@Param("id") long id);

    Optional<Transaction> findByPacketHash(String packetHash);

    boolean existsByPacketHash(String packetHash);

    /**
     * A user's latest payments, sent or received. PostgreSQL answers this with
     * the two (vpa, received_at DESC) indexes from V4, combined.
     */
    @Query("""
            select t from Transaction t
            where t.senderVpa = :vpa or t.receiverVpa = :vpa
            order by t.receivedAt desc
            limit 20""")
    List<Transaction> findLatestInvolving(@Param("vpa") String vpa);
}
