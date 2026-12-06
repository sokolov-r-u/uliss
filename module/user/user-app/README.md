# User service

`module/user/user-app` (`:user`, package `io.uliss.user_service`) owns user profiles and onboarding. It exposes
authenticated REST endpoints and an internal gRPC service whose contract lives in `module/user/user-api`.

## Structure

- `grpc/UserGrpcService` parses internal gRPC requests, delegates to the profile service, and maps invalid auth
  identifiers to gRPC status errors.
- `controller/ProfileController` takes the current profile identifier from the validated JWT `userId` claim and exposes
  onboarding operations.
- `service/UserProfileService` is the transactional orchestrator for profile creation and command submission.
- `service/MessageService` seeds, reads, and transitions onboarding messages while participating in the service
  transaction.
- `onboarding/OnboardingCommand` implementations contain step-specific rules and are collected by command code.

`config/GrpcSecurityConfig` accepts only auth's service token on gRPC (signature from the auth JWKS, `iss`,
`aud=user-service`, scope `user.info`); a user token is rejected there, and the service token has no `userId`, so it is
rejected by REST.

The auth service calls `getUserInfo(authId)` during user-token creation. The service finds or creates the profile for
that auth UUID, seeds onboarding messages, and returns profile data used in token claims.

## Onboarding model

The `profile.messages` catalog defines a command code and whether it is blocking. `profile.user_message` records each
user's state with the composite user/message identifier.

Current commands are:

- `SET_DISPLAY_NAME`: blocking; requires a display name with a visible character and without control or invisible
  characters, except the zero-width joiners Persian names and emoji sequences need (stored in NFC), and completes the
  message.
- `COMPLETE_PROFILE`: optional; stores birth date and gender when supplied, otherwise records the step as skipped.

Pending messages are returned blocking-first (then by code). Only a pending step can be submitted: the step's row is
locked first, so a double submit applies once, and a step already completed, skipped or never seeded for the user
answers 409 `ONBOARDING_STEP_NOT_PENDING` (the endpoint is not a profile editor). A new step consists of a catalog migration, an `OnboardingCommand`
component, tests, and corresponding client handling; the dispatcher does not require a new conditional branch.

## REST API

Controller mappings are declared below `/users`; `uliss.web.path-prefix: /user` makes the `:security` `WebMvcPathPrefixConfig` add `/user` to all REST controllers.

- `GET /user/users/me/onboarding` returns pending onboarding messages.
- `POST /user/users/me/onboarding` accepts `{command, displayName?, birthDate?, gender?}` and returns no content on
  success.

- `GET /user/users/me/features` returns the user's feature flags (`note-resummarize`, `chat-web-search`), evaluated for the
  JWT `userId` from the flagd file (`:feature-flags`); available during onboarding.

Skipping `COMPLETE_PROFILE` uses the same POST with empty optional fields. There is no separate skip endpoint. The web
implementation is documented in `module/web/README.md` once its migration is complete.

```bash
./gradlew :user:test
./gradlew :user:integrationTest
```

Integration tests require Docker/Testcontainers. Starting the service requires explicit permission.

