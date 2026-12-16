package com.demo.upimesh.model;

import java.math.BigDecimal;

/** What the API (and the account cache) holds for an account: no PIN hash. */
public record AccountView(String vpa, String holderName, BigDecimal balance,
                          boolean pinLocked, int pinFailedAttempts) {

    public static AccountView from(Account a) {
        return new AccountView(a.getVpa(), a.getHolderName(), a.getBalance(),
                a.isPinLocked(), a.getPinFailedAttempts());
    }
}
