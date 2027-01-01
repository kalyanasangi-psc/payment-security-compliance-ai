// Core SaaS backend (ADR-0001 modular monolith; versions per ADR-0031).
plugins {
    java
    checkstyle
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
    id("com.diffplug.spotless") version "8.12.0"
    id("org.cyclonedx.bom") version "3.6.1"
}

group = "com.psc"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

// CVE-2026-118028 (critical, RewriteValve; not used here): Spring Boot 4.2.0 manages Tomcat 11.0.27,
// fixed in 11.0.29. Remove once the Spring Boot version manages 11.0.29 or later.
extra["tomcat.version"] = "11.0.29"

// Locked dependency versions (gradle.lockfile) let SCA tools see the full Java dependency graph.
dependencyLocking {
    lockAllConfigurations()
}

tasks.register("resolveAndLockAll") {
    notCompatibleWithConfigurationCache("Resolves all configurations to write lock state")
    doFirst {
        require(gradle.startParameter.isWriteDependencyLocks) { "Run with --write-locks" }
    }
    doLast {
        configurations.filter { it.isCanBeResolved }.forEach { it.resolve() }
    }
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    // Increment 1.2: persistence (Spring JDBC + Flyway), OIDC client (BFF), JDBC sessions.
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-client")
    implementation("org.springframework.boot:spring-boot-starter-session-jdbc")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")
    // Increment 1.4: Compliance Pack SDK (composite build) for pack installation and rules (ADR-0033).
    implementation("com.psc:compliance-pack-sdk")
    // Audit anchors in S3 (ADR-0017 amendment 5). HTTP through the JDK's own client: no Netty, no Apache
    // HTTP client and no native code (aws-crt); AnchorStoresTest fails if one of them comes back.
    implementation(platform("software.amazon.awssdk:bom:2.61.7"))
    implementation("software.amazon.awssdk:url-connection-client")
    implementation("software.amazon.awssdk:s3") {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
        exclude(group = "software.amazon.awssdk", module = "apache-client")
        exclude(group = "software.amazon.awssdk", module = "apache5-client")
        exclude(group = "software.amazon.awssdk.crt", module = "aws-crt")
    }
    // Login tokens for the database (ADR-0017 amendment 6).
    implementation("software.amazon.awssdk:rds") {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
        exclude(group = "software.amazon.awssdk", module = "apache-client")
        exclude(group = "software.amazon.awssdk", module = "apache5-client")
        exclude(group = "software.amazon.awssdk.crt", module = "aws-crt")
    }
    // The emergency password of the database, for the job that sets it up (ADR-0024 rev 6).
    implementation("software.amazon.awssdk:secretsmanager") {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
        exclude(group = "software.amazon.awssdk", module = "apache-client")
        exclude(group = "software.amazon.awssdk", module = "apache5-client")
        exclude(group = "software.amazon.awssdk.crt", module = "aws-crt")
    }
    // PDF reports, written directly from the data (ADR-0023 amendment 1). Only the reporting module uses it.
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    // Increment 1.2b: WebAuthn step-up (ADR-0032).
    implementation("com.webauthn4j:webauthn4j-core:0.32.0.RELEASE")
    // webauthn4j signatures carry JetBrains nullability annotations (compile-time only, Apache-2.0).
    compileOnly("org.jetbrains:annotations:26.1.0")
    testCompileOnly("org.jetbrains:annotations:26.1.0")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-oauth2-client-test")
    testImplementation("org.springframework.boot:spring-boot-starter-session-jdbc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    // Contract tests: validate responses against OpenAPI component schemas.
    testImplementation("com.networknt:json-schema-validator:3.0.9")
    testImplementation("tools.jackson.dataformat:jackson-dataformat-yaml")
    // Emulated WebAuthn authenticator for step-up tests.
    testImplementation("com.webauthn4j:webauthn4j-test:0.32.0.RELEASE")
    // Test CA for the pipeline mTLS listener (1.5c): the same Bouncy Castle already locked as a
    // test-only transitive of webauthn4j-test (approved exception), now also on the test compile path.
    testImplementation("org.bouncycastle:bcpkix-jdk18on:1.86")
    // Module boundaries enforced with ArchUnit until Spring Modulith 2.2 (Boot 4.2 line) is GA.
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
    // Test-compile: the release-gate report listener (TestExecutionListener).
    testImplementation("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror", "-parameters"))
}

// Pack operator command, local and test profiles only (ADR-0034 §8):
// SPRING_PROFILES_ACTIVE=local ./gradlew packOperator --args="install --pack ..."
tasks.register<JavaExec>("packOperator") {
    group = "application"
    description = "Runs the audited pack operator command (install, advisory, withdraw, entitle, revoke, sync-sources)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.psc.core.packregistry.internal.PackOperatorMain"
}

// Audit restore procedure (ADR-0017 amendment 2 point 8): ./gradlew auditRestore
// (exit 0 declared, 1 refused, 2 environment error, 4 waiting for approvals). Local mode only.
tasks.register<JavaExec>("auditRestore") {
    group = "verification"
    description = "Runs the resumable audit restore procedure after a lossy database restore."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.psc.core.audit.internal.restore.AuditRestoreMain"
    isIgnoreExitValue = true
    doLast {
        val code = executionResult.get().exitValue
        if (code != 0) {
            throw GradleException("audit restore exit code $code (1 refused, 2 error, 4 waiting for approvals)")
        }
    }
}

// Audit batcher (ADR-0017 amendment 5): ./gradlew auditBatch, or once with --args="anchor-pending"
// (exit 0 done, 1 not everything anchored, 2 error). A workload of its own outside local and test.
tasks.register<JavaExec>("auditBatch") {
    group = "application"
    description = "Seals audit records and writes their anchors every five minutes until stopped."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.psc.core.audit.internal.merkle.AuditBatchMain"
}

// Audit verifier (ADR-0017 amendment 1): ./gradlew auditVerify (exit 0 verified, 1 mismatch, 2 error)
tasks.register<JavaExec>("auditVerify") {
    group = "verification"
    description = "Recomputes every audit Merkle chain and checks batch rows and anchors (read-only)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.psc.core.audit.internal.merkle.AuditVerifierMain"
    // Gradle maps every failure to exit 1; keep the verifier's own code visible (review 1.3b L4).
    // Production runs the class directly to get exit 0/1/2.
    isIgnoreExitValue = true
    doLast {
        val code = executionResult.get().exitValue
        if (code != 0) {
            throw GradleException("audit verifier exit code $code (1 = mismatch, 2 = environment error)")
        }
    }
}

// Evidence provenance verifier (release gate 7; V24): ./gradlew provenanceVerify
// (exit 0 complete, 1 incomplete, 2 error). Read-only, as psc_provenance_verifier.
tasks.register<JavaExec>("provenanceVerify") {
    group = "verification"
    description = "Checks every evidence version's mandatory provenance (read-only)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.psc.core.evidence.internal.provenance.ProvenanceVerifierMain"
    isIgnoreExitValue = true
    doLast {
        val code = executionResult.get().exitValue
        if (code != 0) {
            throw GradleException("provenance verifier exit code $code (1 = incomplete, 2 = environment error)")
        }
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Tests only: SchedulerSeparationTest asks the JDK which thread of which pool runs a job.
    jvmArgs("--add-opens", "java.base/java.util.concurrent=ALL-UNNAMED")
    // Release-gate reports say whether the whole suite ran or a --tests selection (GateReport).
    systemProperty(
        "psc.gate-report.filtered",
        gradle.startParameter.taskRequests
            .any { request -> request.args.contains("--tests") }
            .toString(),
    )
    // Keep captured test output (which can include synthetic credentials) out of the XML reports
    // that CI keeps as artefacts (ADR-0015 amendment 1).
    reports.junitXml.includeSystemOutLog = false
    reports.junitXml.includeSystemErrLog = false
    // CI runs with --quiet: name a failed test there, with the kind and place of the error only.
    testLogging.quiet {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT
    }
    // Testcontainers on macOS uses Colima (TEST_STRATEGY section 6) unless DOCKER_HOST is set.
    val colimaSocket = file("${System.getProperty("user.home")}/.colima/default/docker.sock")
    if (System.getenv("DOCKER_HOST") == null && colimaSocket.exists()) {
        environment("DOCKER_HOST", "unix://${colimaSocket.path}")
        environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "/var/run/docker.sock")
    }
}

checkstyle {
    toolVersion = "14.5.0"
    configFile = file("config/checkstyle/checkstyle.xml")
    maxWarnings = 0
}

spotless {
    java {
        googleJavaFormat()
        removeUnusedImports()
        trimTrailingWhitespace()
        endWithNewline()
    }
    kotlinGradle {
        target("*.gradle.kts")
        ktlint()
    }
}

// Review 1.3c M6: the interim pack operator command, the migration job, the audit batcher
// and the database setup are not part of the production Core artefact.
tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    exclude("com/psc/core/packregistry/internal/PackOperatorMain*.class")
    exclude("com/psc/core/shared/persistence/DatabaseSetup*.class", "com/psc/core/shared/persistence/MasterPassword*.class")
    exclude("com/psc/core/shared/persistence/MigrateMain*.class")
    exclude("com/psc/core/audit/internal/merkle/AuditBatchMain*.class")
}

// The migration job (review 1.3c M6 follow-up): runs Flyway as the owner role and exits.
val migrateJar by tasks.registering(org.springframework.boot.gradle.tasks.bundling.BootJar::class) {
    group = "build"
    description = "Packages the database migration job."
    archiveClassifier.set("migrate")
    mainClass.set("com.psc.core.shared.persistence.MigrateMain")
    targetJavaVersion.set(java.targetCompatibility)
    classpath(sourceSets.main.map { it.runtimeClasspath })
    exclude("com/psc/core/packregistry/internal/PackOperatorMain*.class")
    exclude("com/psc/core/shared/persistence/DatabaseSetup*.class", "com/psc/core/shared/persistence/MasterPassword*.class")
    exclude("com/psc/core/audit/internal/merkle/AuditBatchMain*.class")
}

// The audit batcher (ADR-0017 amendment 5): its own workload, because only its role writes anchors.
val auditBatchJar by tasks.registering(org.springframework.boot.gradle.tasks.bundling.BootJar::class) {
    group = "build"
    description = "Packages the audit batcher."
    archiveClassifier.set("audit-batch")
    mainClass.set("com.psc.core.audit.internal.merkle.AuditBatchMain")
    targetJavaVersion.set(java.targetCompatibility)
    classpath(sourceSets.main.map { it.runtimeClasspath })
    exclude("com/psc/core/packregistry/internal/PackOperatorMain*.class")
    exclude("com/psc/core/shared/persistence/DatabaseSetup*.class", "com/psc/core/shared/persistence/MasterPassword*.class")
    exclude("com/psc/core/shared/persistence/MigrateMain*.class")
}

// Sets up the business database of a cell (ADR-0024 rev 6). Only its role may read the emergency password.
val databaseSetupJar by tasks.registering(org.springframework.boot.gradle.tasks.bundling.BootJar::class) {
    group = "build"
    description = "Packages the job that sets up the database."
    archiveClassifier.set("database-setup")
    mainClass.set("com.psc.core.shared.persistence.DatabaseSetupMain")
    targetJavaVersion.set(java.targetCompatibility)
    classpath(sourceSets.main.map { it.runtimeClasspath })
    exclude("com/psc/core/packregistry/internal/PackOperatorMain*.class")
    exclude("com/psc/core/shared/persistence/MigrateMain*.class")
    exclude("com/psc/core/audit/internal/merkle/AuditBatchMain*.class")
}
tasks.named("assemble") { dependsOn(migrateJar, auditBatchJar, databaseSetupJar) }

// One DLP rule set for every unit (ADR-0010 amendment 1): Core packages the file of the shared
// psc-dlp package (libs/psc-dlp), for log scrubbing and the assessment version pin.
tasks.processResources {
    from("../libs/psc-dlp/src/psc_dlp/rules/dlp-rules.json") { into("dlp") }
    // One tool contract (increment 1.6a): Core validates tool inputs against the reviewed
    // agent-tools.json, not a copy.
    from("../documentation/architecture/api/agent-tools.json") { into("agentrun") }
}
