plugins {
    id("io.uliss.spring-boot-app")
    id("io.uliss.jpa-conventions")
    id("io.uliss.docker-conventions")
}

version = "0.0.1"

val promptEval = sourceSets.create("promptEval") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
configurations[promptEval.implementationConfigurationName].extendsFrom(configurations.implementation.get())
configurations[promptEval.runtimeOnlyConfigurationName].extendsFrom(configurations.runtimeOnly.get())

val promptEvalTest = sourceSets.create("promptEvalTest") {
    compileClasspath += sourceSets.main.get().output + promptEval.output
    runtimeClasspath += sourceSets.main.get().output + promptEval.output
}
configurations[promptEvalTest.implementationConfigurationName]
    .extendsFrom(configurations[promptEval.implementationConfigurationName])
configurations[promptEvalTest.runtimeOnlyConfigurationName]
    .extendsFrom(configurations[promptEval.runtimeOnlyConfigurationName])

dependencies {
    implementation(project(":security"))
    implementation(project(":database"))
    testImplementation(testFixtures(project(":database")))
    implementation(project(":exception"))
    implementation(project(":logging"))
    implementation(project(":validation"))
    implementation(project(":monitoring"))
    implementation(project(":feature-flags"))
    testImplementation(testFixtures(project(":feature-flags")))

    implementation(libs.spring.ai.starter.deepseek)
    implementation(libs.spring.ai.starter.openai)
    implementation(libs.pgvector)

    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("tools.jackson.module:jackson-module-kotlin")

    testImplementation("io.projectreactor:reactor-test")
    testImplementation(libs.jqwik)
    testImplementation(libs.jqwik.kotlin)
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    add(promptEvalTest.implementationConfigurationName, "org.jetbrains.kotlin:kotlin-test-junit5")
    add(promptEvalTest.runtimeOnlyConfigurationName, "org.junit.platform:junit-platform-launcher")
}

tasks.register<JavaExec>("promptEval") {
    description = "Run the live standalone note prompt evaluation manually."
    group = "verification"
    classpath = promptEval.runtimeClasspath
    mainClass = "io.uliss.note_service.eval.PromptEvalKt"
    workingDir = rootProject.projectDir
}

tasks.register<JavaExec>("promptEvalHistory") {
    description = "Compare saved prompt evaluation runs or link a pull request locally."
    group = "verification"
    classpath = promptEval.runtimeClasspath
    mainClass = "io.uliss.note_service.eval.PromptEvalKt"
    systemProperty("uliss.promptEval.historyOnly", "true")
    workingDir = rootProject.projectDir
}

tasks.named<ProcessResources>(promptEval.processResourcesTaskName) {
    from("src/main/resources/application.yaml") { rename { "note-prompt-eval-application.yaml" } }
}

tasks.register<Test>("promptEvalTest") {
    description = "Verify the standalone prompt-evaluation harness with local stubs."
    group = "verification"
    testClassesDirs = promptEvalTest.output.classesDirs
    classpath = promptEvalTest.runtimeClasspath
    useJUnitPlatform()
}

// SCHEMA.md: NoteSchemaSnapshotIntegrationTest compares it, updateSchemaSnapshot rewrites it
val schemaSnapshot = layout.projectDirectory.file("SCHEMA.md")

tasks.withType<Test>().configureEach {
    systemProperty("note.schema.file", schemaSnapshot.asFile.absolutePath)
    inputs.files(schemaSnapshot).withPropertyName("schemaSnapshot").optional()
}

tasks.register<Test>("updateSchemaSnapshot") {
    description = "Rewrites SCHEMA.md from the note schema after all migrations (Docker/Testcontainers)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("integration") }
    filter { includeTestsMatching("io.uliss.note_service.schema.NoteSchemaSnapshotIntegrationTest") }
    systemProperty("note.schema.update", "true")
    outputs.upToDateWhen { false }
}
