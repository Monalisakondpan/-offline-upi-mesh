package com.demo.upimesh.model;

import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;

import java.util.Optional;

public interface AccountRepository extends JpaRepository<Account, String> {

    /**
     * SELECT ... FOR UPDATE: loads the account and holds a row lock until the
     * transaction ends, so concurrent payments on the same account queue up
     * instead of failing. Waits at most 3 s for the lock.
     * Callers must lock several accounts in a fixed order (see SettlementService).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
    @Query("select a from Account a where a.vpa = :vpa")
    Optional<Account> lockByVpa(String vpa);

    /** Only the PIN hash, without loading (and caching) the whole entity. */
    @Query("select a.pinHash from Account a where a.vpa = :vpa")
    Optional<String> findPinHash(String vpa);
}
