package com.demo.upimesh.model;

import jakarta.persistence.*;

import java.math.BigDecimal;

/**
 * Simulated bank account. In a real system this would live in the bank's core,
 * not in our service. For the demo, we own the ledger.
 *
 * Never returned by the API directly (it holds the PIN hash): see {@link AccountView}.
 */
@Entity
@Table(name = "accounts")
public class Account {

    @Id
    @Column(length = 100)
    private String vpa; // Virtual Payment Address, e.g. "alice@demo"

    @Column(nullable = false, length = 100)
    private String holderName;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal balance;

    /** BCrypt( SHA-256-hex(PIN) ). The packet carries SHA-256-hex(PIN). */
    @Column(nullable = false, length = 100)
    private String pinHash;

    @Column(nullable = false)
    private int pinFailedAttempts;

    @Column(nullable = false)
    private boolean pinLocked;

    @Version  // Optimistic locking — prevents lost updates on concurrent transfers
    private Long version;

    protected Account() {} // for JPA

    public String getVpa() { return vpa; }
    public String getHolderName() { return holderName; }
    public BigDecimal getBalance() { return balance; }
    public String getPinHash() { return pinHash; }
    public int getPinFailedAttempts() { return pinFailedAttempts; }
    public boolean isPinLocked() { return pinLocked; }
    public Long getVersion() { return version; }

    public void debit(BigDecimal amount) { this.balance = balance.subtract(amount); }
    public void credit(BigDecimal amount) { this.balance = balance.add(amount); }

    /** A wrong PIN was used. Locks the PIN once {@code maxAttempts} wrong tries in a row are reached. */
    public void recordWrongPin(int maxAttempts) {
        pinFailedAttempts++;
        if (pinFailedAttempts >= maxAttempts) {
            pinLocked = true;
        }
    }

    public void recordCorrectPin() {
        pinFailedAttempts = 0;
    }

    public void unlockPin() {
        pinLocked = false;
        pinFailedAttempts = 0;
    }
}
