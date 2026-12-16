package com.demo.upimesh.controller;

import com.demo.upimesh.model.AppUser;
import com.demo.upimesh.model.AppUserRepository;
import com.demo.upimesh.observability.PaymentMetrics;
import com.demo.upimesh.security.JwtService;
import com.demo.upimesh.security.TokenDenylist;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AuthenticationManager authenticationManager;
    private final AppUserRepository users;
    private final JwtService jwtService;
    private final TokenDenylist denylist;
    private final PaymentMetrics metrics;

    public AuthController(AuthenticationManager authenticationManager, AppUserRepository users,
                          JwtService jwtService, TokenDenylist denylist, PaymentMetrics metrics) {
        this.authenticationManager = authenticationManager;
        this.users = users;
        this.jwtService = jwtService;
        this.denylist = denylist;
        this.metrics = metrics;
    }

    public record LoginRequest(@NotBlank @Size(max = 50) String username,
                               @NotBlank @Size(max = 100) String password) {}

    public record LoginResponse(String accessToken, String tokenType, long expiresInSeconds,
                                String username, String role, String vpa) {}

    /**
     * Username + password in, signed access token out. Wrong username and wrong
     * password give the same answer, so the endpoint does not reveal which
     * usernames exist.
     */
    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest req) {
        try {
            authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(req.username(), req.password()));
        } catch (AuthenticationException e) {
            log.warn("Failed login for '{}'", req.username());
            metrics.login(false);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "invalid_credentials", "message", "Wrong username or password."));
        }
        AppUser user = users.findByUsername(req.username()).orElseThrow();
        JwtService.IssuedToken token = jwtService.issue(user);
        log.info("Login: {} ({})", user.getUsername(), user.getRole());
        metrics.login(true);
        return ResponseEntity.ok(new LoginResponse(
                token.value(), "Bearer",
                Duration.between(Instant.now(), token.expiresAt()).toSeconds(),
                user.getUsername(), user.getRole().name(), user.getVpa()));
    }

    /** Revokes the token used for this request; it stops working immediately. */
    @PostMapping("/logout")
    public Map<String, String> logout(@AuthenticationPrincipal Jwt jwt) {
        denylist.revoke(jwt.getId(), jwt.getExpiresAt());
        log.info("Logout: {}", jwt.getSubject());
        return Map.of("status", "logged_out");
    }
}
