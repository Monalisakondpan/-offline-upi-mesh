package com.demo.upimesh.controller;

import com.demo.upimesh.model.TransactionView;
import com.demo.upimesh.security.CurrentUser;
import com.demo.upimesh.service.LedgerService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/transactions")
public class TransactionController {

    private final LedgerService ledger;

    public TransactionController(LedgerService ledger) {
        this.ledger = ledger;
    }

    /** ADMIN: the latest 20 of everyone's. USER: their own latest 20, sent or received. */
    @GetMapping
    public List<TransactionView> list(@AuthenticationPrincipal Jwt jwt) {
        CurrentUser me = CurrentUser.from(jwt);
        return me.isAdmin() ? ledger.recent() : ledger.recentFor(me.vpa());
    }

    /**
     * A user asking for someone else's transaction gets 404, not 403, so ids
     * cannot be probed to learn which transactions exist.
     */
    @GetMapping("/{id}")
    public ResponseEntity<TransactionView> get(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        CurrentUser me = CurrentUser.from(jwt);
        return ResponseEntity.of(ledger.find(id).filter(tx -> me.isAdmin()
                || (me.vpa() != null && (me.vpa().equals(tx.senderVpa()) || me.vpa().equals(tx.receiverVpa())))));
    }
}
