plugins {
    java
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.protobuf)
    alias(libs.plugins.jooq.codegen)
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
    implementation(project(":libs-java"))
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.spring.boot.starter.grpc.server)
    implementation(libs.grpc.protobuf)
    implementation(libs.grpc.stub)
    implementation(libs.protobuf.java)
    implementation(libs.jooq)
    implementation(libs.flyway.core)
    implementation(libs.hikari)
    implementation(libs.nimbus.jose.jwt)
    implementation(libs.opentelemetry.api)
    runtimeOnly(libs.flyway.postgresql)
    runtimeOnly(libs.postgresql)

    jooqCodegen(libs.jooq.meta.extensions)

    testImplementation(platform(libs.spring.boot.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testImplementation(libs.archunit)
    testImplementation(libs.jqwik)
    testImplementation(libs.grpc.services)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.kafka)
    testImplementation(libs.postgresql)
    testImplementation(libs.opentelemetry.sdk.testing)
    testRuntimeOnly(libs.junit.launcher)
}

// Java code for the contracts is generated at build time and never committed.
sourceSets {
    main {
        proto {
            srcDir(rootProject.file("contracts/proto"))
        }
    }
}

val protocArtifact = libs.protobuf.compiler.get().toString()
val grpcPluginArtifact = libs.grpc.codegen.get().toString()

protobuf {
    protoc {
        artifact = protocArtifact
    }
    plugins {
        create("grpc") {
            artifact = grpcPluginArtifact
        }
    }
    generateProtoTasks {
        all().configureEach {
            // Without this option the stubs need the javax.annotation library.
            plugins.maybeCreate("grpc").option("@generated=omit")
        }
    }
}

// jOOQ reads the migration files themselves, so the build needs no database.
jooq {
    configuration {
        generator {
            database {
                name = "org.jooq.meta.extensions.ddl.DDLDatabase"
                properties {
                    property {
                        key = "scripts"
                        value = "src/main/resources/db/migration/*.sql"
                    }
                    property {
                        key = "sort"
                        value = "flyway"
                    }
                    property {
                        key = "defaultNameCase"
                        value = "lower"
                    }
                }
            }
            target {
                packageName = "dev.atlas.ledger.adapter.out.postgres.jooq"
                directory = layout.buildDirectory.dir("generated-sources/jooq").get().asFile.path
            }
        }
    }
}

sourceSets.main {
    java.srcDir(tasks.named("jooqCodegen"))
}

tasks.named("jooqCodegen") {
    inputs.dir("src/main/resources/db/migration")
    outputs.dir(layout.buildDirectory.dir("generated-sources/jooq"))
}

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
    // jqwik keeps failing samples in a file; keep it out of the source tree.
    systemProperty("jqwik.database", layout.buildDirectory.file("jqwik-database").get().asFile.path)
    inputs.file("db/init-roles.sh")
    systemProperty("atlas.postgres.image", postgresImage.get())
    systemProperty("atlas.kafka.image", kafkaImage.get())
    // The tests sign with the committed development keys.
    val devEnv = rootProject.layout.projectDirectory.file("infra/compose/dev.env").asFile
    inputs.file(devEnv)
    systemProperty("atlas.dev.env", devEnv.path)
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Mutation testing of the domain, where the rules about money are. Run with "make mutation".
pitest {
    pitestVersion = libs.versions.pitest.core.get()
    junit5PluginVersion = libs.versions.pitest.junit5.get()
    targetClasses = listOf("dev.atlas.ledger.domain.*")
    targetTests = listOf("dev.atlas.ledger.domain.*")
    mutationThreshold = 85
    threads = 4
    timestampedReports = false
    outputFormats = listOf("HTML", "XML")
    jvmArgs = listOf("-Djqwik.database=" + layout.buildDirectory.file("jqwik-database").get().asFile.path)
}

// The plugin would ask every main source directory, generated ones included, and fails on that with a
// ConcurrentModificationException. The mutated classes are all written by hand.
tasks.withType<info.solidsoft.gradle.pitest.PitestTask>().configureEach {
    sourceDirs.setFrom(layout.projectDirectory.dir("src/main/java"))
}

// One runnable jar, with a fixed name for the Dockerfile.
tasks.bootJar {
    archiveFileName = "ledger.jar"
}

tasks.jar {
    enabled = false
}
