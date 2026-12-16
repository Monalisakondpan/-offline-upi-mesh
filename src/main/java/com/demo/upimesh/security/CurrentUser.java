package com.demo.upimesh.security;

import org.springframework.security.oauth2.jwt.Jwt;

/** The caller, as described by their verified access token. */
public record CurrentUser(String username, String role, String vpa) {

    public static CurrentUser from(Jwt jwt) {
        return new CurrentUser(jwt.getSubject(), jwt.getClaimAsString("role"), jwt.getClaimAsString("vpa"));
    }

    public boolean isAdmin() {
        return "ADMIN".equals(role);
    }
}
