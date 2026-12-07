# Watchlist JWT identity fix

## Goal

Make every `/v1/watchlists` operation use the authenticated Keycloak JWT `sub` as the owner ID. Remove the `demo-user` fallback so one portfolio user can never read or mutate another user's watchlists.

Kind: bugfix  
Lead repo/service: `am-market` / `am-market-data`  
Target validation environment: preprod after local tests (the reported reproduction is dev)  
Branch: `fix/watchlist-jwt-identity`

## Source plan

Conversation request and live dev reproduction:

- Authenticated `GET /v1/watchlists` returned HTTP 500.
- The exception queried `{ userId: "demo-user", isDefault: true }` despite a real Keycloak bearer token.
- The token contains a real portfolio user ID in `sub`.
- Fix must be planned and reviewed before implementation.

Coverage verdict: the initial two-file proposal was **partial**. It found the controller fallback but missed that security is effectively disabled and the configured decoder does not match the RS256 Keycloak token.

## Current system (verified)

- `WatchlistController` reads optional `X-User-Id` on all eight operations and defaults it to `demo-user`.
- `CustomJwtConverter` already maps JWT `sub` into `UserContext.userId`.
- `CustomJwtAuthenticationToken` exposes that context but does not return the user ID from `getName()`.
- `SecurityConfig` protects `/v1/**` only when `security.enabled=true`; the application default is `SECURITY_ENABLED=false`.
- The active `security` profile sets `am.security.enabled=true`, a different property, so the intended protection is not activated.
- `SecurityConfig` builds an HMAC decoder while the supplied Keycloak access token is RS256; the security profile already provides issuer/JWKS configuration.
- Mongo stores watchlist ownership in `user_id`. Repository/service methods already scope reads and writes by the supplied user ID, so the downstream ownership flow can be reused.

## Implementation plan

1. Align security activation with the existing `am.security.enabled` profile property while retaining an explicit `SECURITY_ENABLED` override.
2. Replace the HMAC decoder with Keycloak JWKS-based RSA verification using the configured `am.security.oidc.jwk-set-uri`.
3. Make `CustomJwtAuthenticationToken.getName()` return the verified JWT `sub` already held in `UserContext.userId`.
4. Replace every `X-User-Id`/`demo-user` controller parameter with the authenticated `Principal`; resolve ownership once through a small controller helper.
5. Keep request and response DTOs unchanged. No OpenAPI response schema, Mongo collection, UI, streaming, or watchlist item behavior changes.
6. Add regression tests for JWT subject propagation, controller ownership delegation, missing authentication, and rejection of a spoofed `X-User-Id` as an identity source.
7. Run focused module tests, then the market-data application compilation/test slice.

## Expected file changes

Production code:

- `market-data-api/.../config/SecurityConfig.java` — activate the intended security property and validate RS256 through JWKS.
- `market-data-api/.../security/CustomJwtConverter.java` — reject tokens without a usable `sub`.
- `market-data-api/.../security/CustomJwtAuthenticationToken.java` — expose verified `sub` through `getName()`.
- `market-data-watchlist/.../controller/WatchlistController.java` — use authenticated `Principal` for all eight operations and remove the header fallback.

Tests (new or extended):

- `market-data-api/.../security/CustomJwtConverterTest.java`
- `market-data-api/.../security/CustomJwtAuthenticationTokenTest.java`
- `market-data-api/.../config/SecurityConfigTest.java`
- `market-data-watchlist/.../controller/WatchlistControllerTest.java`

No Helm, Mongo entity/repository, DTO, UI, gateway, Kafka, or WebSocket file is expected to change.

## Expected request flow

1. Client sends `Authorization: Bearer <token>`.
2. Spring Security validates signature, issuer/time claims through Keycloak JWKS.
3. `CustomJwtConverter` maps verified `sub` to `UserContext.userId`.
4. Authentication name exposes that same ID.
5. Watchlist controller passes it to existing user-scoped service/repository queries.
6. Missing or invalid tokens are rejected before controller execution with 401.

## Compatibility and non-goals

- API paths and JSON bodies remain unchanged.
- `X-User-Id` is no longer trusted for public watchlist ownership.
- Existing watchlist documents are not deleted or rewritten.
- Existing duplicate `demo-user` documents are not silently deleted; they can be reconciled separately after backup if still needed.
- This fix does not change market ticks, Kafka, WebSocket streaming, quote calculation, or UI rendering.

## Failure and corner-case matrix

| Case | Trigger | Expected | Covered by |
|---|---|---|---|
| Valid portfolio token | Verified JWT with `sub` | Query only that `sub` | controller + token unit tests |
| Spoofed identity header | JWT user A plus `X-User-Id: user-B` | Header ignored; user A used | security/controller regression test |
| Missing token | No bearer token | 401; controller/service not called | security test |
| Invalid/expired token | Bad signature or expired JWT | 401; controller/service not called | security test |
| Missing `sub` | Verified token without subject | Authentication rejected or controlled 401; never `demo-user` | converter/token test |
| Keycloak JWKS unavailable | Decoder cannot validate a new token | Fail closed with 401/503 path; never fallback identity | security configuration test/manual test |
| Existing user has no list | Valid `sub`, no watchlist | Existing default-seeding behavior runs for that user | existing service behavior + controller test |
| Legacy duplicate defaults | More than one default for same real user | Remains an explicit data-integrity incident, not auto-deleted | documented non-goal; separate repair |

## Test plan

1. Unit: authentication token `getName()` equals JWT `sub`.
2. Unit: each controller operation delegates using `Principal.getName()`.
3. Unit/security: supplied `X-User-Id` cannot override authenticated identity.
4. Security slice: no token and invalid token return 401.
5. Security slice: valid RS256 test JWT reaches the controller as its subject.
6. Build: focused Maven tests for `market-data-api` and `market-data-watchlist`, followed by application test/compile slice.
7. Preprod smoke: call `GET /v1/watchlists` with a valid token and confirm logs/query use its `sub`, never `demo-user`.

## Review passes

### Pass 1 — 7.5/10

Gap found: changing only controller signatures would leave security disabled in deployed environments and an incompatible HMAC decoder. It could produce null principals or reject RS256 tokens once enabled.

### Pass 2 — 9.7/10

Filled gaps: property alignment, JWKS verification, fail-closed behavior, spoofed-header regression, all controller operations, and compatibility boundaries are explicit.

Delivery: 10/10  
Design: 10/10  
Agent scorecard: Product 9.5, Architecture 9.5, Data/identity 10, Consistency 9.5, Reliability 9.5, Security 10, Observability 9, Testability 10, Operability 9.5, Implementability 10. Overall: **9.7/10**.  
Adversarial review: no blocker or major gap.  
Agent satisfied: **yes**.

