package com.demo.upimesh.model;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface TransactionRepository extends JpaRepository<Transaction, Long> {
    List<Transaction> findTop20ByOrderByIdDesc();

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
