package com.demo.upimesh.model;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

public interface OutboxRepository extends JpaRepository<OutboxEntry, Long> {

    /** Accepted payments RabbitMQ has not confirmed yet (the relay's work list). */
    @Query("""
            select o.transactionId from OutboxEntry o
            where o.publishedAt is null and o.createdAt < :before
            order by o.createdAt""")
    List<Long> findUnpublished(@Param("before") Instant before, org.springframework.data.domain.Limit limit);

    /**
     * Published a while ago but still not finished: the message was lost or
     * dead-lettered. Re-sent a limited number of times.
     */
    @Query("""
            select o.transactionId from OutboxEntry o, Transaction t
            where t.id = o.transactionId
              and o.publishedAt < :before
              and t.status in (com.demo.upimesh.model.TransactionStatus.RECEIVED,
                               com.demo.upimesh.model.TransactionStatus.DECRYPTED)
              and o.publishCount < :maxPublishes
            order by o.publishedAt""")
    List<Long> findStuck(@Param("before") Instant before, @Param("maxPublishes") int maxPublishes,
                         org.springframework.data.domain.Limit limit);

    @Transactional
    @Modifying
    @Query("update OutboxEntry o set o.publishedAt = :at, o.publishCount = o.publishCount + 1 where o.transactionId = :id")
    int markPublished(@Param("id") long transactionId, @Param("at") Instant at);

    /** Ciphertexts of finished payments are no longer needed: delete them (data minimisation). */
    @Transactional
    @Modifying
    @Query("""
            delete from OutboxEntry o where o.transactionId in (
                select t.id from Transaction t
                where t.status in (com.demo.upimesh.model.TransactionStatus.SETTLED,
                                   com.demo.upimesh.model.TransactionStatus.REJECTED,
                                   com.demo.upimesh.model.TransactionStatus.FAILED))""")
    int deleteFinished();

    long countByPublishedAtIsNull();

    @Query("""
            select count(o) from OutboxEntry o, Transaction t
            where t.id = o.transactionId and o.publishCount >= :maxPublishes
              and t.status in (com.demo.upimesh.model.TransactionStatus.RECEIVED,
                               com.demo.upimesh.model.TransactionStatus.DECRYPTED)""")
    long countGivenUp(@Param("maxPublishes") int maxPublishes);
}
