package com.am.marketdata.api.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CustomJwtAuthenticationTokenTest {

    @Test
    void exposesVerifiedSubjectAsPrincipalName() {
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "RS256")
                .subject("portfolio-user-123")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
        UserContext user = new UserContext(
                "portfolio-user-123", "user@example.com", "User", null, null, List.of());

        CustomJwtAuthenticationToken authentication =
                new CustomJwtAuthenticationToken(jwt, user, List.of());

        assertThat(authentication.getName()).isEqualTo("portfolio-user-123");
    }
}
