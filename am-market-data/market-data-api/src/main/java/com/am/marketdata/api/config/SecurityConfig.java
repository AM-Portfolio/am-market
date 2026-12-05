package com.am.marketdata.api.config;

import com.am.marketdata.common.log.AppLogger;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import jakarta.annotation.PostConstruct;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final AppLogger log = AppLogger.getLogger();

    // The security profile uses am.security.enabled; SECURITY_ENABLED remains an explicit deployment override.
    @Value("${SECURITY_ENABLED:${am.security.enabled:${security.enabled:true}}}")
    private boolean securityEnabled;

    @Value("${OIDC_JWKS_URI:${am.security.oidc.jwk-set-uri:http://localhost:8001/realms/am-realm/protocol/openid-connect/certs}}")
    private String jwkSetUri;

    @Value("${OIDC_ISSUER_URI:${am.security.oidc.issuer-uri:http://localhost:8001/realms/am-realm}}")
    private String issuerUri;

    @Value("${JWT_SECRET:${am.security.jwt.secret:}}")
    private String jwtSecret;

    @PostConstruct
    public void init() {
        String methodName = "init";
        log.info(methodName, "=".repeat(80));
        log.info(methodName, "SECURITY CONFIGURATION INITIALIZED");
        log.info(methodName, "=".repeat(80));

        if (securityEnabled) {
            log.info(methodName, "Mode: PRODUCTION (Security ENABLED)");
            log.info(methodName, "✓ JWT Validation is ACTIVE");
            log.info(methodName, "✓ Protected endpoints: /v1/watchlists and its subroutes");
        } else {
            log.info(methodName, "Mode: DEVELOPMENT (Security DISABLED)");
            log.warn(methodName, "⚠️  WARNING: All endpoints are PUBLIC");
        }
        log.info(methodName, "=".repeat(80));
    }

    @Bean
    @Order(1)
    public SecurityFilterChain watchlistFilterChain(HttpSecurity http) throws Exception {
        configureStatelessSecurity(http);
        http.securityMatcher("/v1/watchlists", "/v1/watchlists/**");

        if (securityEnabled) {
            http.authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                    .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> jwt
                            .decoder(jwtDecoder())
                            .jwtAuthenticationConverter(new com.am.marketdata.api.security.CustomJwtConverter())));
        } else {
            http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        }

        return http.build();
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        String methodName = "filterChain";
        log.info(methodName, "Configuring Security Filter Chain...");
        configureStatelessSecurity(http);

        if (securityEnabled) {
            http.authorizeHttpRequests(auth -> {
                auth
                        .requestMatchers(
                                "/actuator/health",
                                "/actuator/health/live",
                                "/actuator/health/ready",
                                "/swagger-ui/**",
                                "/v3/api-docs/**",
                                "/v3/api-docs.yaml",
                                "/ws/**",
                                "/v1/market-data/auth/**")
                        .permitAll()
                        .anyRequest().authenticated();
            })
            .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> jwt
                    .decoder(jwtDecoder())
                    .jwtAuthenticationConverter(new com.am.marketdata.api.security.CustomJwtConverter())));

        } else {
            log.warn(methodName, "Applying DEVELOPMENT security configuration (ALL ENDPOINTS PUBLIC)");
            http.authorizeHttpRequests(auth -> {
                auth.anyRequest().permitAll();
            });
        }

        return http.build();
    }

    private void configureStatelessSecurity(HttpSecurity http) throws Exception {
        http.cors(cors -> cors.configure(http))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable());
    }

    @Bean
    public JwtDecoder jwtDecoder() {
        NimbusJwtDecoder oidcDecoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
        oidcDecoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuerUri));

        NimbusJwtDecoder hs256Decoder = null;
        if (jwtSecret != null && !jwtSecret.isBlank()) {
            javax.crypto.SecretKey key = new javax.crypto.spec.SecretKeySpec(
                    jwtSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256");
            hs256Decoder = NimbusJwtDecoder.withSecretKey(key)
                    .macAlgorithm(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256)
                    .build();
        }

        final NimbusJwtDecoder fallbackDecoder = hs256Decoder;
        return token -> {
            try {
                return oidcDecoder.decode(token);
            } catch (org.springframework.security.oauth2.jwt.JwtException oidcEx) {
                if (fallbackDecoder != null) {
                    return fallbackDecoder.decode(token);
                }
                throw oidcEx;
            }
        };
    }
}
