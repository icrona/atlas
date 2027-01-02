// The Gradle build is rooted at the repository root, so that every Java service can read contracts/.
rootProject.name = "atlas"

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

// Shared technical code, with no domain code (ADR-0023). The name says which language it is.
include("libs-java")
project(":libs-java").projectDir = file("libs/java")

include("ledger")
project(":ledger").projectDir = file("services/ledger")

include("payments")
project(":payments").projectDir = file("services/payments")
