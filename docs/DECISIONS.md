# Architecture decisions: cross-module

Current architecture decisions. Follow the [repository decision rules](../AGENTS.md#architecture-decisions)
when adding or superseding an entry.

## 2026-10-15 — Decision logs live next to the code

- **Context:** most decisions are now made during autonomous work and were only kept in gitignored task files.
- **Decision:** every module keeps its own `DECISIONS.md`; decisions spanning several modules go here.
- **Consequences:** a decision is committed together with the code that implements it.
- **Source:** `docs/tasks/2026-10-15-review-fixes.md`.

## 2026-10-15 — DEBUG call tracing is a pre-production tool

- **Context:** `LoggingAspect` logs every service/repository call with arguments and results at DEBUG, and the example
  environment sets `LOG_LEVEL_ULISS=debug`.
- **Decision:** keep it while the project is pre-production; mask secrets with `@Sensitive` (see
  `module/lib/logging/DECISIONS.md`). User prompts and other user content must not be logged in production — logging
  is reworked before the move (`docs/TECH_DEBT.md`, "Rework logging before production").
- **Consequences:** logs and Dozzle currently contain user content; not acceptable for production.
- **Source:** `docs/tasks/2026-10-15-review-fixes.md`.

## 2026-10-16 — Service path prefix comes from a property

- **Context:** user and note each kept an identical `WebMvcPathPrefixConfig` differing only in the prefix string.
- **Decision:** one `WebMvcPathPrefixConfig` in `:security`, enabled by `uliss.web.path-prefix`; each service sets the
  property in its `application.yaml`. Replaces the per-service copies.
- **Consequences:** a `@WebMvcTest` imports `WebMvcPathPrefixConfig` explicitly and needs the property in its test
  `application.yaml`; a service without the property gets no prefix.
- **Source:** `docs/tasks/2026-10-16-code-quality-cleanup.md`.

## 2026-10-16 — `:security` reads `SYSTEM_AUDITOR` from `:database` at compile time only

- **Context:** the "no user" auditor value was declared in both `:database` and `:security` to avoid a dependency.
- **Decision:** the constant lives only in `:database`; `:security` uses `compileOnly(project(":database"))`. Kotlin
  inlines `const val`, so `:security` has no runtime dependency on `:database` and its tests start without JPA.
- **Consequences:** only `const val` declarations of `:database` may be used from `:security`; anything else fails at
  runtime in a service without `:database`.
- **Source:** `docs/tasks/2026-10-16-code-quality-cleanup.md`.

## 2026-10-16 — gRPC calls to user-service carry a service token signed by auth

- **Context:** user-service gRPC permitted every call, so anyone reaching port 9090 could resolve any auth id to a
  profile id and display name (review item №6).
- **Decision:** auth signs a short-lived JWT with its own signing key for each user-service call (`sub=auth-service`,
  `aud=user-service`, `scope=user.info`, 5 minutes, cached), without calling its own token endpoint. user-service
  validates it on gRPC with a dedicated decoder (JWKS, `iss`, `aud`) and requires `SCOPE_user.info`. A reserved
  all-zero `userId` was rejected: the token would pass the REST resource server, and user tokens would pass gRPC.
  The contract constants live in `UserServiceAuth` in `user-api`. Compose publishes 9090 and 5432 on loopback only.
- **Consequences:** auth and user-service must be deployed together; user-service needs the auth JWKS reachable for
  gRPC as well. No TLS yet.
- **Source:** `docs/tasks/2026-10-16-review-remaining-fixes.md`.

## 2026-10-16 — Services refuse users until blocking onboarding is done

- **Context:** only the SPA enforced blocking onboarding steps; when loading the steps failed it let the user in, and
  no service checked that a display name was set (review item №23). More mandatory steps may follow.
- **Decision:** user-service reports `onboarding_required` (any pending blocking message) in `GetUserInfo`; auth adds
  the access-token claim `onboardingRequired: true` only while it is true. `:security` registers
  `OnboardingGuardInterceptor`, which answers `403 ONBOARDING_REQUIRED` for every handler not marked
  `@AllowedDuringOnboarding` (the mediator `AuthController` and user-service onboarding endpoints are). The SPA keeps
  onboarding blocking when the steps fail to load, force-refreshes the session after the last blocking step, and starts
  onboarding again on `403 ONBOARDING_REQUIRED` (refreshing a stale token when nothing blocking is left).
- **Consequences:** the claim lags behind the database until the next refresh, so the SPA refresh after the last
  blocking step is part of the contract. A new endpoint that must work during onboarding needs the annotation. A new
  blocking step needs SPA support, or users of an older SPA are refused until they reload.
- **Source:** `docs/tasks/2026-10-16-review-remaining-fixes.md`.

## 2026-10-18 — Home deployment serves uliss.home over HTTPS from a local CA

- **Context:** Dictation requires a secure browser context. The same image also runs behind an Ingress that can
  terminate TLS.
- **Decision:** The web image serves HTTP by default. Home Compose selects its TLS nginx templates through
  `NGINX_ENVSUBST_TEMPLATE_DIR` and mounts the local CA-issued certificate read-only. The certificate covers
  `uliss.home` and `auth.uliss.home`. Port 80 redirects to HTTPS except for the health check. Both template sets share `uliss-app.conf`.
  Nginx serves the SPA and proxies browser-facing auth to `auth:9000`; service-to-service traffic uses the
  internal HTTP URL. Compose sets the HTTPS callback and secure auth cookie.
- **Consequences:** Devices must trust the local CA. Nginx overwrites the forwarded host, protocol and port and
  clears `Forwarded` and `X-Forwarded-Prefix`. Auth uses Spring's forwarded-header handling and trusts its proxy,
  so direct access to auth stays on loopback. Home Compose uses no HSTS. Configuration and certificate renewal
  are documented in [deployment](DEPLOYMENT.md#https-for-the-home-deployment).
- **Source:** [Earlier deployment decisions](https://github.com/sokolov-r-u/uliss/blob/70a67f5dfc19c7c1b48b360f102115d7bd3f4cb0/docs/DECISIONS.md#2026-10-18--home-deployment-serves-ulisshome-over-https-from-a-local-ca).

## 2026-10-21 — Signing out ends the auth server session through OIDC end-session

- **Context:** sign-out only revoked the refresh token. The auth server's browser session lived on, so the SPA's
  automatic login right after sign-out got a new code without a password.
- **Decision:** the mediator requests `scope=openid profile` and passes the `id_token` through. `POST /oauth2/logout`
  takes `{refreshToken, idToken}`, revokes, and answers `{redirectUrl}` — the auth server's `/connect/logout` with
  `id_token_hint`, `client_id` and `post_logout_redirect_uri` (`FRONTEND_URL/signed-out`, registered on the web client
  from `AUTH_CLIENT_POST_LOGOUT_URLS`). The SPA keeps the `id_token` with its tokens, navigates the whole page there,
  and lands on a "signed out" page that does not start a login by itself. The auth server's first chain now matches
  `endpointsMatcher`, so `/userinfo` and `/connect/logout` work.
- **Consequences:** the logout response changes from 204 to 200 with a body. A session started before this change has
  no `id_token`, so its sign-out falls back to revocation only.
- **Source:** task `docs/tasks/2026-10-21-code-review-fixes.md`, block 2.

## 2026-10-21 — Resource servers require the web client audience

- **Context:** user and note services checked only `iss` and a `userId` claim; any token of the same issuer with a
  `userId` (an id token, a future service token) would have been accepted.
- **Decision:** `security.yml` sets `spring.security.oauth2.resourceserver.jwt.audiences` to `FRONTEND_CLIENT_ID`;
  auth issues user access tokens with `aud` = the web client id.
- **Source:** task `docs/tasks/2026-10-21-code-review-fixes.md`, block 4.

## 2026-10-21 — Signing out in one tab signs out the whole browser

- **Context:** before tokens were shared in `localStorage`, a tab that signed in silently through the auth
  server session has its own authorization, which end-session left alone (Spring Authorization Server only ends the
  HTTP session), so it kept refreshing for up to 90 days; a duplicated tab kept its copied access token for 15 minutes.
- **Decision:** auth remembers the ID token's `sid` of every authorization (`SessionTrackingAuthorizationService`,
  `auth.authorization_session`, V8) and its end-session handler removes all authorizations of that `sid` before
  ending the HTTP session. Other browsers of the same user are untouched. The initiating tab announces sign-out
  on a `BroadcastChannel`, then revokes and clears the shared tokens. Receiving tabs clear their own chat state
  and open `/signed-out` if they were signed in.
- **Consequences:** Without `BroadcastChannel`, tabs do not get the immediate navigation. Clearing the browser's
  tokens does not revoke already-issued access tokens at resource servers. They remain valid until expiry
  (15 minutes for the web client).
- **Source:** task `docs/tasks/2026-10-21-code-review-fixes.md`, block 23.

## 2026-10-21 — Dependency updates arrive as two monthly Dependabot PRs reviewed by hand

- **Context:** one PR per dependency produced 14 open PRs a week, and a single grouped PR is all-or-nothing: a major
  upgrade that breaks the build blocks every safe patch in it.
- **Decision:** `.github/dependabot.yml` sends one monthly PR for GitHub Actions (merged when CI is green, then the
  first `docker-publish` run on `main` is checked) and one monthly multi-ecosystem PR for Gradle, npm and Docker.
  The second is reviewed in the bot branch: each update is taken (fixed there if needed) or reverted and recorded in
  `docs/TECH_DEBT.md` ("Deferred dependency migrations") with a task file. Majors are not ignored, so every one stays
  visible; the only ignore is `eclipse-temurin` majors, because the runtime moves between Java LTS releases by hand.
- **Consequences:** while a migration is deferred, the monthly PR arrives red and the same revert is repeated by hand.
- **Source:** Dependabot PR #80 review; commits `1e0fc15`, `3a97a5a` and the commit that dropped the major ignores.

## 2026-10-21 — Security patches ahead of Spring Boot override BOM properties

- **Context:** An image scan can require patch versions ahead of the current BOM.
- **Decision:** Prefer the versions managed by Spring Boot. When a security fix must land earlier, set the relevant
  version in the catalog and the relevant BOM property in `io.uliss.kotlin-conventions` as a project property,
  so the Boot plugin's BOM import sees it. Track each override and the Boot version that removes it in
  [technical debt](TECH_DEBT.md).
- **Source:** task `docs/tasks/2026-10-21-image-security-fixes.md`, block 1.

## 2026-10-21 — base-jre removes the Pebble binary of the Ubuntu base

- **Context:** `ubuntu:26.04`, under `eclipse-temurin`, is a rockcraft build that ships Canonical's Pebble
  (`/usr/bin/pebble`, a Go binary) outside dpkg. Its Go runtime fails `scan-images`, and `apt-get upgrade` cannot
  patch it.
- **Decision:** `infra/docker/base-jre/Dockerfile` deletes `/usr/bin/pebble` and `/var/lib/pebble`; Jib sets the
  entrypoint and nothing runs Pebble. The `base-jre` tag in `gradle.properties.example` follows the temurin tag
  (`25.0.4.1_1`) instead of republishing new content under the old one.
- **Consequences:** Dependabot bumps only the `FROM` line; the tag is updated by hand in the same PR.
- **Source:** task `docs/tasks/2026-10-21-image-security-fixes.md`, block 2.

## 2026-10-21 — Kotlin follows the Spring Boot BOM

- **Context:** A Kotlin update failed during Build Tools API classpath resolution. The plugin and BOM compiler
  mismatch was the suspected cause.
- **Decision:** Keep the Kotlin compiler and plugins aligned with the Spring Boot BOM. Match the protobuf and
  gRPC generators to their managed runtime versions when upgrading Spring Boot. The former Jackson overrides and
  the hardcoded Boot-version guard were removed with the move to Boot 4.2.
- **Source:** [Earlier dependency decisions](https://github.com/sokolov-r-u/uliss/blob/70a67f5dfc19c7c1b48b360f102115d7bd3f4cb0/docs/DECISIONS.md#2026-10-21--kotlin-follows-the-spring-boot-bom) and Dependabot PR #121.

## 2026-10-28 — Claude Code rules without exceptions are hooks; project skills replace Superpowers

- **Context:** CLAUDE.md rules are read by the model and followed most of the time, not every time. Superpowers
  injected its bootstrap into every session, pushed its own brainstorming and plan flow against the task lifecycle,
  and most of its skills were forbidden or unused here.
- **Decision:** rules with zero exceptions live in `.claude/hooks/` (bash + jq, tested by
  `.claude/hooks/test/run.sh`) and permission rules in `.claude/settings.json`, which is now committed. Test first
  is enforced by a deterministic hook (`tdd-gate.sh`: a test edit plus a red Gradle run of the same module in the
  session), not by an LLM validator such as TDD Guard, which supports neither Kotlin nor Gradle. Superpowers and the
  plugins duplicating built-ins (`code-review`, `code-simplifier`) are disabled for the project; project skills
  `tdd` and `debugging` originally replaced them. The shared collection now owns skills (see the decision below).
- **Consequences:** a hook can block a legitimate call; the fix is to change the hook with its tests, not to work
  around it. Env files are off limits to the agent. Personal permissions stay in `settings.local.json`.
- **Source:** task `docs/tasks/2026-10-28-claude-tooling.md`, blocks 1–5.

## 2026-11-01 — Claude may pull and merge on task branches

- **Context:** `bash-guard.sh` blocked every `git pull` and `git merge`, so updating a branch from `main` always went
  through the user, even when the user had asked for it in chat; the hook cannot see the chat.
- **Decision:** the hook allows `git pull` and `git merge` on a task branch; a rebasing pull (`--rebase`, `-r`,
  `pull.rebase` set on the command line or in git config) stays blocked as a history rewrite. On `main` only
  `--ff-only` and `merge --abort` pass, so no merge commit lands there. `gh pr merge`, push, reset, rebase, tag and
  clean stay blocked. Replaces the merge/pull part of "Claude Code rules without exceptions are hooks" (2026-10-28).
- **Source:** commit `0be0aa0` and the follow-up fix; task `docs/tasks/2026-11-01-dependabot-november.md`.

## 2026-11-01 — Feature flags through OpenFeature with an in-process flagd file

- **Context:** the first flag (`note-resummarize`, a prompt-testing tool) must turn on per user and without a
  restart, behind a standard API, without another container.
- **Decision:** a shared `:feature-flags` library evaluates flags through the OpenFeature SDK with the flagd provider
  reading `infra/flags/flags.json` in-process; targeting uses `targetingKey` = the JWT `userId`. Each service checks
  its own flags (`note` guards its endpoint); the web client reads the user's flags from `GET /user/users/me/features`
  (user-service, allowed during onboarding), and the key list is `FeatureFlagKeys.ALL`. Unleash was rejected for its
  extra ~200–400 MB container, own flag tables in user-service for being outside its role, Togglz for lacking
  confirmed Spring Boot 4 support. There is no admin UI: flags change by editing the file on the server.
- **Consequences:** the real file stays out of git like `infra/.env`; a missing or invalid file means every flag is
  off. An admin UI later means switching the provider (e.g. Unleash) behind the same OpenFeature calls.
- **Source:** task `docs/tasks/2026-11-01-note-resummarize.md`, blocks 1–2.

## 2026-12-03 — Shared repository instructions move to AGENTS.md

- **Context:** Uliss is moving from Claude Code to Codex while keeping Claude Code available during the transition.
- **Decision:** Root and module `AGENTS.md` files own shared instructions. Claude Code imports them from its
  `CLAUDE.md` files and keeps its client-specific tooling.
- **Consequences:** Existing Claude Code settings and hooks continue to apply there. Matching automatic guard
  coverage in Codex is a separate migration step. The design prototype and artifact publishing channels stay
  in their current tools.
- **Source:** task `docs/tasks/2026-12-03-codex-docs-migration.md` and the
  [earlier workflow decision](https://github.com/sokolov-r-u/uliss/blob/70a67f5dfc19c7c1b48b360f102115d7bd3f4cb0/docs/DECISIONS.md#2026-10-28--spec-driven-discussion-is-a-project-skill-not-spec-kit-or-kiro).

## 2026-12-06 — Enable chat web search independently for a message

- **Decision:** The chat composer always offers the per-message choice. Note-service saves the choice on the
  owned turn and binds it to the request fingerprint. On each generation attempt, including retry and lease
  recovery, it offers the tool if the saved choice or the owner's `chat-web-search` flag is true. The model
  decides whether to call the tool.
- **Consequences:** Existing turns and older clients default the per-message choice to off. With the flag off,
  only explicitly selected turns can use the tool. A retry reuses the saved choice. Notes search and stored
  web evidence remain available independently of tool availability.
- **Source:** PR #127 and [prior flag gating](https://github.com/sokolov-r-u/uliss/blob/70a67f5dfc19c7c1b48b360f102115d7bd3f4cb0/docs/DECISIONS.md#2026-12-06--opt-in-to-web-search-for-each-chat-turn).

## 2026-12-14 — Documentation presents current decisions

- **Context:** Readers had to reconstruct current rules from a sequence of replacements.
- **Decision:** Use one glossary and separate product rules, an architecture reference, and project and module
  decision logs. Consolidate partial replacements and keep superseded text in Git history, linking to pinned
  revisions when useful.
- **Source:** [Issue #144](https://github.com/sokolov-r-u/uliss/issues/144).

## 2026-12-16 — Use shared Agent Skills for the engineering workflow

- **Context:** Local skills and working modes duplicated the shared collection and imposed additional publication steps.
- **Decision:** Use shared Agent Skills and GitHub Issues for agreed backlog scope. `ready-for-agent` records readiness.
  An explicit implementation request starts work. An explicit PR request authorizes task branch publication and PR
  creation or update. Verify CI on the PR head. Repository constraints live in [AGENTS.md](../AGENTS.md).
- **Source:** [Previous workflow](https://github.com/sokolov-r-u/uliss/blob/9be8b41a/docs/WORKFLOW_GIT.md).
