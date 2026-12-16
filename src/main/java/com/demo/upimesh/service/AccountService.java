package com.demo.upimesh.service;

import com.demo.upimesh.model.Account;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.AccountView;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Optional;

/**
 * Read side of accounts, with a cache-aside cache in Redis.
 *
 * Every logged-in dashboard asks for its balance every few seconds, so reads
 * are served from the "accounts" cache. Writes (settlement, PIN changes) evict
 * the affected entries AFTER the database transaction commits. Evicting
 * before the commit would let a concurrent read put the old balance straight
 * back into the cache. Entries also expire after a TTL as a safety net.
 */
@Service
public class AccountService {

    public static final String CACHE = "accounts";

    private final AccountRepository accounts;
    private final CacheManager cacheManager;

    public AccountService(AccountRepository accounts, CacheManager cacheManager) {
        this.accounts = accounts;
        this.cacheManager = cacheManager;
    }

    @Cacheable(cacheNames = CACHE, key = "#vpa", unless = "#result == null")
    @Transactional(readOnly = true)
    public AccountView get(String vpa) {
        return accounts.findById(vpa).map(AccountView::from).orElse(null);
    }

    @Transactional(readOnly = true)
    public List<AccountView> all() {
        return accounts.findAll(Sort.by("vpa")).stream().map(AccountView::from).toList();
    }

    /** Who can be paid: VPA and name only, like a UPI contact lookup. */
    @Transactional(readOnly = true)
    public List<Contact> directory() {
        return accounts.findAll(Sort.by("vpa")).stream()
                .map(a -> new Contact(a.getVpa(), a.getHolderName())).toList();
    }

    @Transactional
    public Optional<AccountView> unlockPin(String vpa) {
        Optional<Account> account = accounts.findById(vpa);
        account.ifPresent(a -> {
            a.unlockPin();
            evictAfterCommit(vpa);
        });
        return account.map(AccountView::from);
    }

    /** Drop cached entries once the current database transaction has committed. */
    public void evictAfterCommit(String... vpas) {
        Cache cache = cacheManager.getCache(CACHE);
        if (cache == null) return;
        Runnable evict = () -> {
            for (String vpa : vpas) {
                if (vpa != null) cache.evict(vpa);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict.run();
                }
            });
        } else {
            evict.run();
        }
    }

    public record Contact(String vpa, String holderName) {}
}
