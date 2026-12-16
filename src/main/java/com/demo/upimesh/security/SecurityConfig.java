package com.demo.upimesh.security;

import com.demo.upimesh.model.AppUserRepository;
import com.demo.upimesh.observability.PaymentMetrics;
import com.demo.upimesh.security.ratelimit.RateLimitFilter;
import com.demo.upimesh.security.ratelimit.RateLimitProperties;
import com.demo.upimesh.security.ratelimit.RateLimiter;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Who may call what.
 *
 * | Who                 | May                                                         |
 * |---------------------|-------------------------------------------------------------|
 * | anyone              | dashboard page, POST /api/auth/login, GET /api/server-key   |
 * | logged-in (STOMP)   | live updates over /ws: own payments; ADMIN: all payments    |
 * | USER                | send money from THEIR OWN account, see their own history    |
 * | any logged-in user  | act as a bridge (upload packets), drive the mesh simulator  |
 * | ADMIN               | see all accounts and transactions, unlock PINs, reset mesh  |
 * | Prometheus / probes | /actuator/health, /info, /prometheus (management port only) |
 *
 * Stateless: no server-side sessions and no cookies. Every API request carries
 * "Authorization: Bearer <JWT>". Because the browser never sends credentials
 * automatically, cross-site request forgery (CSRF) does not apply and CSRF
 * tokens are switched off.
 */
@Configuration
@EnableConfigurationProperties({SecurityProperties.class, RateLimitProperties.class})
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    @Bean
    SecurityFilterChain api(HttpSecurity http, RateLimiter rateLimiter, RateLimitProperties limits,
                            JwtAuthenticationConverter jwtConverter, PaymentMetrics metrics) throws Exception {
        http
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .httpBasic(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.GET, "/", "/favicon.ico", "/error").permitAll()
                // STOMP client library, served from a local webjar (works offline, no CDN)
                .requestMatchers(HttpMethod.GET, "/webjars/**").permitAll()
                // WebSocket handshake. The JWT is checked in the STOMP CONNECT frame
                // (StompAuthInterceptor): browsers cannot add headers to the handshake.
                .requestMatchers(HttpMethod.GET, "/ws").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/server-key").permitAll()
                // Health and metrics are served on the separate management port (9081),
                // which is not published outside the Docker network / Kubernetes cluster.
                .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**",
                        "/actuator/info", "/actuator/prometheus").permitAll()
                .requestMatchers("/api/admin/**").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/accounts").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/mesh/reset").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/demo/send").hasRole("USER")
                .requestMatchers("/api/**").authenticated()
                .anyRequest().denyAll())
            .oauth2ResourceServer(rs -> rs
                .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtConverter))
                .authenticationEntryPoint((req, res, e) ->
                        writeError(res, 401, "unauthorized", "Log in first, or your session has expired.")))
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint((req, res, e) ->
                        writeError(res, 401, "unauthorized", "Log in first, or your session has expired."))
                .accessDeniedHandler((req, res, e) ->
                        writeError(res, 403, "forbidden", "Your role is not allowed to do this.")))
            .addFilterAfter(new RateLimitFilter(rateLimiter, limits, metrics), BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    // ------------------------------------------------------------ passwords

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService userDetailsService(AppUserRepository users) {
        return username -> users.findByUsername(username)
                .map(u -> User.withUsername(u.getUsername())
                        .password(u.getPasswordHash())
                        .roles(u.getRole().name())
                        .disabled(!u.isEnabled())
                        .build())
                .orElseThrow(() -> new UsernameNotFoundException(username));
    }

    @Bean
    AuthenticationManager authenticationManager(UserDetailsService uds, PasswordEncoder encoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(uds);
        provider.setPasswordEncoder(encoder);
        return new ProviderManager(provider);
    }

    // ------------------------------------------------------------ JWT

    @Bean
    SecretKey jwtSigningKey(SecurityProperties props) {
        String secret = props.jwtSecret();
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException(
                    "upi.security.jwt-secret (env JWT_SECRET) must be at least 32 bytes for HMAC-SHA256");
        }
        if (secret.startsWith("dev-only")) {
            log.warn("Using the built-in development JWT secret. Set JWT_SECRET for anything but local use.");
        }
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey key) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(key));
    }

    /** Checks signature, expiry, issuer, and that the token was not revoked by logout. */
    @Bean
    JwtDecoder jwtDecoder(SecretKey key, TokenDenylist denylist) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        OAuth2TokenValidator<Jwt> notRevoked = jwt -> jwt.getId() != null && denylist.isRevoked(jwt.getId())
                ? OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Token has been revoked", null))
                : OAuth2TokenValidatorResult.success();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(SecurityProperties.ISSUER), notRevoked));
        return decoder;
    }

    /** Turns the token's "role" claim into a Spring authority such as ROLE_ADMIN. */
    @Bean
    JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter roles = new JwtGrantedAuthoritiesConverter();
        roles.setAuthoritiesClaimName("role");
        roles.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(roles);
        return converter;
    }

    private static void writeError(HttpServletResponse res, int status, String code, String message)
            throws IOException {
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        res.getWriter().write("{\"error\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }
}
