# Architecture reference

See [product rules](DOMAIN.md) for user-facing behavior and [project decisions](DECISIONS.md) for cross-module
rationale. Module READMEs describe their runtime contracts.

## Module boundaries

| Area | Owns |
| --- | --- |
| [Web](../module/web/README.md) | React SPA, browser session, chat and note workflows, Sky rendering |
| [Auth](../module/auth/README.md) | OAuth2/OIDC, sign-in and registration, auth schema |
| [User service](../module/user/user-app/README.md) | Profiles, onboarding, internal user-info gRPC, user schema |
| [Note service](../module/note/note-app/README.md) | Chats, summaries, notes, placements, Sky data, retrieval and the note schema |
| [Security](../module/lib/security/README.md) | Shared resource-server checks, onboarding enforcement and OAuth mediation |
| [Design system](../module/lib/uliss-design-system/README.md) | Shared visual tokens, React components and auth assets |

Other shared libraries provide database infrastructure, errors, logging, monitoring, validation and feature flags.
The [Gradle settings](../settings.gradle.kts) give the full module mapping.

## Browser and service requests

The SPA calls same-origin routes. Nginx or the development proxy directs `/user` and `/note` traffic to the
owning services. The OAuth mediator talks to auth while auth fetches profile and onboarding data from user-service
through the internal gRPC contract. User and note endpoints validate the access token and enforce blocking
onboarding. Each executable service owns its schema. See [deployment](DEPLOYMENT.md) for routing and topology.

## Chat turns

Note-service persists chat messages and turn state, assembles the current chat context, and streams reply events to
the browser. The browser can recover from a disconnect using the stored turn and message state. The assistant can
retrieve related notes within the user's scope and use public web search when enabled for the attempt. See
[chat and summary APIs](../module/note/note-app/README.md#chat-and-summary-apis) for the request and retry contracts.

## JaCoCo merging (`jacocoRootReport`)

`jacocoRootReport` (root `build.gradle.kts`) merges per-module `build/jacoco/{test,integrationTest}.exec` +
`build/classes/kotlin/main` from all subprojects except `uliss-design-system` into a single
`build/reports/jacoco/jacocoRootReport/{html/index.html,jacocoRootReport.xml}`. Both jacoco tasks
(the per-module `jacocoTestReport` and `jacocoRootReport`) merge exec data from both `test` and
`integrationTest` (JaCoCo attaches to both automatically — both tasks are of type `Test`; JaCoCo
matches exec↔classes by the CRC64 hash of the bytecode, not by project, so shared libraries without
their own tests, e.g. `:database`, correctly get coverage from the exec of whichever modules actually
use them). `integrationTest` is not forced via `dependsOn` — it requires Docker/Testcontainers,
so `./gradlew build`/`check` stay Docker-independent; its exec is only picked up if it's already on
disk from a previous run. Modules without a `test.exec`/`integrationTest.exec` are skipped lazily
(`fileTree` over existing files), which doesn't fail the task. Excluded from classDirectories are
`io/uliss/api/**` (generated protobuf/gRPC) and `**/*ApplicationKt.class`
(the Kotlin file-class with a top-level `fun main()` — unreachable by any test: `@SpringBootTest`
boots the context via `SpringApplicationBuilder` directly, without calling `main()`, and actually
running the application requires explicit permission under the root `AGENTS.md`).

## Convention plugins

Shared configuration is factored out into the included build `module/lib/gradle-plugins` (not
duplicated across modules):

- `io.uliss.kotlin-conventions` — base Kotlin/Spring module (library): toolchain,
  `group = io.uliss`, Spring BOM via dependency-management, strict JSR-305 nullability (`-Xjsr305=strict`), JUnit Platform,
  the `integrationTest` task, JaCoCo coverage report (`test` only).
- `io.uliss.spring-boot-app` — inherits `kotlin-conventions` + applies the plugin
  `org.springframework.boot`. For executable applications (`auth`, `user-service`, `note-service`).
- `io.uliss.jpa-conventions` — applies `org.jetbrains.kotlin.plugin.jpa` (no-arg for
  JPA entities). Apply in modules with JPA entities (`auth`, `database`).

Versions of build plugins (kotlin-gradle-plugin, spring-boot-gradle-plugin, etc.) are declared
as `[libraries]` in `gradle/libs.versions.toml` and wired in
`gradle-plugins/build.gradle.kts` via `implementation(libs.*)`.

Inside a precompiled script plugin, the type-safe `libs` accessor isn't available (gradle/gradle#15383),
so in `io.uliss.kotlin-conventions.gradle.kts` the catalog is read via the runtime API
`VersionCatalogsExtension` (`findVersion`/`findLibrary`). Versions of BOM-managed starters
(`spring-boot-starter-*`) are not put in the catalog — their version is already unified via the BOM
version.

## Library auto-configuration & config

Libraries self-configure and are picked up by applications without explicit bean imports:

- Each lib registers its own `*AutoConfiguration` via
  `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`
  (`security`, `database`, `exception`, `logging`).
- A lib places `<module>.yml` (`database.yml`, `exception.yml`, `security.yml`) in its
  resources, and the application imports it in its own `application.yaml` via
  `spring.config.import: classpath:<module>.yml`
  (example — `module/auth/src/main/resources/application.yaml`).

## Note summary and RAG pipeline

Chat summarization is asynchronous. CREATE and BRANCH reserve a `GENERATING` note with a chat link, a summary
request and an outbox event. UPDATE reserves work for the existing main note. Requests capture the message boundary
so later messages do not change the in-flight input. Workers claim events using short transactions with
`FOR UPDATE SKIP LOCKED`, perform embedding, retrieval and model calls outside a surrounding transaction, and
publish index work with the committed note changes. Failures are recorded with the corresponding request or
note state. See [the note-service contract](../module/note/note-app/README.md#chat-and-summary-apis).

The selected chat messages are the summary input. Ownership-filtered retrieval can provide related notes as
untrusted secondary context. Note-service owns the `note.rag_chunks` table and performs exact cosine search after filtering
by user. A tenant-aware ANN index would need production measurements to justify it. Spring AI handles splitting
and embeddings. A readable note can have indexing work pending.

The status SSE endpoint reads PostgreSQL immediately and polls an ownership-filtered status projection. It closes
when the note settles or the stream times out. A READY note stays open during a pending summary update. This lets
the client reconnect to any instance without a shared in-memory event stream. See
[status delivery](../module/note/note-app/README.md#note-api-and-status-delivery) and [technical debt](TECH_DEBT.md).
