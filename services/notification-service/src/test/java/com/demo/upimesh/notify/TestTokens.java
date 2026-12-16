package com.demo.upimesh.notify;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

/** Mints tokens the way payment-service does (same key, issuer and claims). */
public final class TestTokens {

    static final String SECRET = "test-secret-0123456789abcdef-0123456789abcdef";
    private static final JwtEncoder ENCODER = new NimbusJwtEncoder(new ImmutableSecret<>(
            new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256")));

    private TestTokens() {}

    public static String user(String name) {
        return token(name, "USER", name + "@demo", "upi-offline-mesh", UUID.randomUUID().toString());
    }

    public static String admin() {
        return token("admin", "ADMIN", null, "upi-offline-mesh", UUID.randomUUID().toString());
    }

    public static String token(String sub, String role, String vpa, String issuer, String jti) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer(issuer).subject(sub).id(jti)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600))
                .claim("role", role);
        if (vpa != null) {
            claims.claim("vpa", vpa);
        }
        return "Bearer " + ENCODER.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims.build())).getTokenValue();
    }
}
