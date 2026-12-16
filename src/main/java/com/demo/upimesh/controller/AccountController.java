package com.demo.upimesh.controller;

import com.demo.upimesh.model.AccountView;
import com.demo.upimesh.security.CurrentUser;
import com.demo.upimesh.service.AccountService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class AccountController {

    private final AccountService accounts;

    public AccountController(AccountService accounts) {
        this.accounts = accounts;
    }

    /** The caller and, for a USER, their own account (served from the cache). */
    @GetMapping("/me")
    public Map<String, Object> me(@AuthenticationPrincipal Jwt jwt) {
        CurrentUser me = CurrentUser.from(jwt);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", me.username());
        body.put("role", me.role());
        body.put("vpa", me.vpa());
        body.put("account", me.vpa() == null ? null : accounts.get(me.vpa()));
        return body;
    }

    /** Payees a user can choose from: VPA and name only, no balances. */
    @GetMapping("/directory")
    public List<AccountService.Contact> directory() {
        return accounts.directory();
    }

    /** ADMIN only (see SecurityConfig): every account with its balance. */
    @GetMapping("/accounts")
    public List<AccountView> all() {
        return accounts.all();
    }

    /** ADMIN only: clear a PIN lock after too many wrong PINs. */
    @PostMapping("/admin/accounts/{vpa}/unlock-pin")
    public ResponseEntity<AccountView> unlockPin(@PathVariable String vpa) {
        return ResponseEntity.of(accounts.unlockPin(vpa));
    }
}
