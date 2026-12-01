package com.am.marketdata.api.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CustomJwtConverterTest {

    private final CustomJwtConverter converter = new CustomJwtConverter();

    @Test
    void mapsJwtSubjectToAuthenticatedUser() {
        CustomJwtAuthenticationToken authentication =
                (CustomJwtAuthenticationToken) converter.convert(jwt("portfolio-user-123"));

        assertThat(authentication.getName()).isEqualTo("portfolio-user-123");
        assertThat(authentication.getUserContext().getUserId()).isEqualTo("portfolio-user-123");
    }

    @Test
    void rejectsTokenWithoutSubject() {
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "RS256")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();

        assertThatThrownBy(() -> converter.convert(jwt))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .hasMessageContaining("JWT subject is required");
    }

    private Jwt jwt(String subject) {
        return Jwt.withTokenValue("test-token")
                .header("alg", "RS256")
                .subject(subject)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
    }
}
