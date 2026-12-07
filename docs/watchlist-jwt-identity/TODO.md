# Watchlist JWT identity TODO

## Review gate

- [x] Reproduce and capture the exact `demo-user` query failure.
- [x] Verify controller, converter, security configuration, Helm values, and Mongo ownership flow.
- [x] Review plan twice and close security/property/algorithm gaps.
- [ ] User reviews and approves this requirement pack.

## Execute after approval

- [x] Align `security.enabled` with the active security profile.
- [x] Configure Keycloak JWKS/RS256 token validation.
- [x] Expose verified JWT `sub` as authentication name.
- [x] Remove all eight `X-User-Id`/`demo-user` watchlist fallbacks.
- [x] Add token, controller, spoofing, and unauthenticated regression tests.
- [x] Run focused Maven tests and application compilation.
- [x] Review diff for unrelated changes and secrets.

## Validation and rollout

- [ ] Validate locally with a generated/test JWT; never store a real token in source or test fixtures.
- [ ] Validate in preprod with Postman workspace request and inspect correlation logs.
- [ ] Confirm authenticated user isolation and 401 failure paths.
- [ ] Write `REPORT.md` only after the test plan passes.
- [ ] Production deployment requires separate explicit approval.

