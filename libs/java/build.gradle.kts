// Shared technical code of the Java services (ADR-0023). It holds no domain code and depends on no service.
plugins {
    `java-library`
    alias(libs.plugins.spotless)
    alias(libs.plugins.pitest)
}

group = "dev.atlas"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

dependencies {
    api(platform(libs.spring.boot.bom))
    // In the signatures a service sees.
    api(libs.opentelemetry.api)
    api(libs.kafka.clients)
    implementation(libs.nimbus.jose.jwt)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testImplementation(libs.archunit)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.kafka)
    testImplementation(libs.opentelemetry.sdk.testing)
    testImplementation(libs.postgresql)
    testRuntimeOnly(libs.junit.launcher)
}

// The library may depend on no other project of this build, and so on no service (ADR-0023).
val projectDependencies =
    configurations.matching { it.name in setOf("api", "implementation", "runtimeOnly", "compileOnly") }
        .flatMap { configuration -> configuration.dependencies.withType<ProjectDependency>().map { it.path } }
check(projectDependencies.isEmpty()) { "libs/java depends on a project: $projectDependencies" }

spotless {
    java {
        target("src/*/java/**/*.java")
        palantirJavaFormat(libs.versions.palantir.java.format.get())
        removeUnusedImports()
    }
}

// Tests use the same images as everything else.
val versions = providers.fileContents(rootProject.layout.projectDirectory.file("versions.env")).asText
fun image(name: String) =
    versions.map { text -> text.lineSequence().first { it.startsWith("$name=") }.substringAfter('=') }
val postgresImage = image("POSTGRES_IMAGE")
val kafkaImage = image("KAFKA_IMAGE")

tasks.test {
    useJUnitPlatform()
    systemProperty("atlas.postgres.image", postgresImage.get())
    systemProperty("atlas.kafka.image", kafkaImage.get())
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Mutation testing of the token rules, where a mistake accepts a forged caller. Run with "make mutation".
pitest {
    pitestVersion = libs.versions.pitest.core.get()
    junit5PluginVersion = libs.versions.pitest.junit5.get()
    targetClasses = listOf("dev.atlas.libs.token.*")
    targetTests = listOf("dev.atlas.libs.token.*")
    mutationThreshold = 85
    threads = 4
    timestampedReports = false
    outputFormats = listOf("HTML", "XML")
}
