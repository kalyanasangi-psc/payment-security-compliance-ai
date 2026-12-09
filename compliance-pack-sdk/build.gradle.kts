// Compliance Pack SDK: schemas, cross-reference checks, canonical bundles, signing interfaces,
// CEL rules runtime and the psc-pack CLI (ADR-0033). Shared by Core (composite build) and the CLI.
plugins {
    `java-library`
    application
    checkstyle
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
    api("tools.jackson.core:jackson-databind:3.1.8")
    implementation("com.networknt:json-schema-validator:3.0.9")
    implementation("dev.cel:cel:0.15.0")
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Schemas are single-sourced in documentation/architecture/schemas (ADR-0033 §1).
tasks.processResources {
    from("../documentation/architecture/schemas") {
        include("*.schema.json")
        into("com/psc/pack/schemas")
    }
}

application {
    mainClass = "com.psc.pack.cli.PscPack"
    applicationName = "psc-pack"
}

// Development-only signing tool (stands in for the signing service until KMS, ADR-0033 §3). Kept
// in its own source set so it is not part of the SDK jar that Core puts on its classpath.
val signing: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output + configurations.runtimeClasspath.get()
    runtimeClasspath += output + compileClasspath
}
sourceSets.test {
    compileClasspath += signing.output
    runtimeClasspath += signing.output
}
val signingJar =
    tasks.register<Jar>("signingJar") {
        from(signing.output)
        archiveClassifier = "signing"
    }
val signScripts =
    tasks.register<CreateStartScripts>("signStartScripts") {
        mainClass = "com.psc.pack.cli.PscPackSign"
        applicationName = "psc-pack-sign"
        outputDir =
            layout.buildDirectory
                .dir("sign-scripts")
                .get()
                .asFile
        classpath = files(signingJar) +
            tasks.jar
                .get()
                .outputs.files + configurations.runtimeClasspath.get()
    }

distributions {
    main {
        contents {
            from(signScripts) { into("bin") }
            from(signingJar) { into("lib") }
        }
    }
}

tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror", "-parameters"))
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Keep captured test output (which can include synthetic credentials) out of the XML reports
    // that CI keeps as artefacts (ADR-0015 amendment 1).
    reports.junitXml.includeSystemOutLog = false
    reports.junitXml.includeSystemErrLog = false
    systemProperty("psc.repo.root", rootDir.parentFile.absolutePath)
}

checkstyle {
    toolVersion = "14.5.0"
    configFile = file("../backend/config/checkstyle/checkstyle.xml")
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
