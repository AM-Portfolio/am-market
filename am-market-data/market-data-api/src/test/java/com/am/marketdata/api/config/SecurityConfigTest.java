package com.am.marketdata.api.config;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SecurityConfigTest {

    private RSAKey rsaKey;
    private RSAKey wrongKey;
    private HttpServer jwksServer;
    private String issuerUri;
    private String jwkSetUri;
    private AnnotationConfigWebApplicationContext context;

    @BeforeEach
    void setUp() throws Exception {
        rsaKey = new RSAKeyGenerator(2048).keyID("test-kid-1").generate();
        wrongKey = new RSAKeyGenerator(2048).keyID("test-kid-1").generate();
        String jwksJson = new JWKSet(rsaKey.toPublicJWK()).toString();

        jwksServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwksServer.createContext("/realms/am-realm/protocol/openid-connect/certs", exchange -> {
            byte[] body = jwksJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        jwksServer.start();

        int port = jwksServer.getAddress().getPort();
        issuerUri = "http://127.0.0.1:" + port + "/realms/am-realm";
        jwkSetUri = issuerUri + "/protocol/openid-connect/certs";
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
        if (jwksServer != null) {
            jwksServer.stop(0);
        }
    }

    @Test
    void createsJwksBackedDecoderForKeycloakTokens() {
        SecurityConfig config = new SecurityConfig();
        ReflectionTestUtils.setField(
                config,
                "jwkSetUri",
                "https://auth.example.test/realms/am/protocol/openid-connect/certs");
        ReflectionTestUtils.setField(config, "issuerUri", "https://auth.example.test/realms/am");

        JwtDecoder decoder = config.jwtDecoder();

        assertThat(decoder).isInstanceOf(NimbusJwtDecoder.class);
    }

    @Test
    void amSecurityEnabledActivatesProtectionWhenExplicitOverrideIsAbsent() throws Exception {
        MockEnvironment env = new MockEnvironment()
                .withProperty("am.security.enabled", "true")
                .withProperty("security.enabled", "false")
                .withProperty("am.security.oidc.jwk-set-uri", jwkSetUri)
                .withProperty("am.security.oidc.issuer-uri", issuerUri);

        MockMvc mockMvc = buildSecurityMockMvc(env);
        ProbeController probe = context.getBean(ProbeController.class);

        mockMvc.perform(get("/v1/watchlists"))
                .andExpect(status().isUnauthorized());

        String invalidSigJwt = signJwt(
                wrongKey,
                issuerUri,
                "portfolio-user-123",
                Instant.now().plusSeconds(300));
        mockMvc.perform(get("/v1/watchlists")
                        .header("Authorization", "Bearer " + invalidSigJwt))
                .andExpect(status().isUnauthorized());

        String expiredJwt = signJwt(
                rsaKey,
                issuerUri,
                "portfolio-user-123",
                Instant.now().minusSeconds(300));
        mockMvc.perform(get("/v1/watchlists")
                        .header("Authorization", "Bearer " + expiredJwt))
                .andExpect(status().isUnauthorized());

        String missingSubjectJwt = signJwt(
                rsaKey,
                issuerUri,
                null,
                Instant.now().plusSeconds(300));
        mockMvc.perform(get("/v1/watchlists")
                        .header("Authorization", "Bearer " + missingSubjectJwt))
                .andExpect(status().isUnauthorized());

        assertThat(probe.invocations.get()).isZero();

        String validJwt = signJwt(
                rsaKey,
                issuerUri,
                "portfolio-user-123",
                Instant.now().plusSeconds(300));
        mockMvc.perform(get("/v1/watchlists")
                        .header("Authorization", "Bearer " + validJwt)
                        .header("X-User-Id", "spoofed-demo-user"))
                .andExpect(status().isOk())
                .andExpect(content().string("portfolio-user-123"));

        assertThat(probe.invocations.get()).isEqualTo(1);

        mockMvc.perform(get("/v1/watchlists/check/TCS"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/v1/watchlists/wl-1/items"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/v1/watchlists/check/TCS")
                        .header("Authorization", "Bearer " + validJwt))
                .andExpect(status().isOk())
                .andExpect(content().string("portfolio-user-123"));
        mockMvc.perform(post("/v1/watchlists/wl-1/items")
                        .header("Authorization", "Bearer " + validJwt))
                .andExpect(status().isCreated())
                .andExpect(content().string("portfolio-user-123"));

        mockMvc.perform(get("/v1/market-calendar/status").param("exchange", "NSE"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/v1/analysis/historical-charts").param("symbols", "TCS").param("range", "1D"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/v1/market-data/ohlc"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/v1/market-calendar/status")
                        .header("Authorization", "Bearer " + invalidSigJwt))
                .andExpect(status().isOk());
    }

    @Test
    void explicitSecurityEnabledFalseOverridesProfileFlag() throws Exception {
        MockEnvironment env = new MockEnvironment()
                .withProperty("SECURITY_ENABLED", "false")
                .withProperty("am.security.enabled", "true")
                .withProperty("am.security.oidc.jwk-set-uri", jwkSetUri)
                .withProperty("am.security.oidc.issuer-uri", issuerUri);

        MockMvc mockMvc = buildSecurityMockMvc(env);

        mockMvc.perform(get("/v1/watchlists"))
                .andExpect(status().isOk())
                .andExpect(content().string("anonymous"));
    }

    private MockMvc buildSecurityMockMvc(MockEnvironment env) {
        context = new AnnotationConfigWebApplicationContext();
        context.setEnvironment(env);
        context.setServletContext(new MockServletContext());
        context.register(TestWebSecuritySliceConfig.class);
        context.refresh();

        Filter securityFilterChain = context.getBean("springSecurityFilterChain", Filter.class);
        return MockMvcBuilders.webAppContextSetup(context)
                .addFilters(securityFilterChain)
                .build();
    }

    private String signJwt(RSAKey signingKey, String issuer, String subject, Instant expiresAt) throws Exception {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .issueTime(Date.from(Instant.now().minusSeconds(10)))
                .expirationTime(Date.from(expiresAt));
        if (subject != null) {
            claims.subject(subject);
        }

        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                claims.build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    @Configuration
    @EnableWebMvc
    @Import({SecurityConfig.class, ProbeController.class})
    static class TestWebSecuritySliceConfig {
    }

    @RestController
    static class ProbeController {
        final AtomicInteger invocations = new AtomicInteger();

        @GetMapping("/v1/watchlists")
        String watchlists(Principal principal) {
            invocations.incrementAndGet();
            return principal == null ? "anonymous" : principal.getName();
        }

        @GetMapping("/v1/watchlists/check/{symbol}")
        String checkWatchlist(Principal principal) {
            return principal.getName();
        }

        @PostMapping("/v1/watchlists/{watchlistId}/items")
        @ResponseStatus(HttpStatus.CREATED)
        String addWatchlistItem(Principal principal) {
            return principal.getName();
        }

        @GetMapping({"/v1/market-calendar/status", "/v1/analysis/historical-charts"})
        void readMarketData() {
        }

        @PostMapping("/v1/market-data/ohlc")
        void readOhlc() {
        }
    }
}
