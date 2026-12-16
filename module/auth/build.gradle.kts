plugins {
    id("io.uliss.spring-boot-app")
    id("io.uliss.jpa-conventions")
    id("io.uliss.docker-conventions")
}

version = "0.0.1"

dependencies {
    implementation(project(":database"))
    testImplementation(testFixtures(project(":database")))
    implementation(project(":exception"))
    implementation(project(":logging"))
    implementation(project(":validation"))
    implementation(project(":uliss-design-system"))
    implementation(project(":user-api"))
    implementation(project(":monitoring"))

    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-authorization-server")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")
    implementation("org.springframework.boot:spring-boot-starter-mail")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("org.springframework.boot:spring-boot-starter-grpc-client")

    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-oauth2-authorization-server-test")
    testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation(libs.jqwik)
    testImplementation(libs.jqwik.kotlin)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}