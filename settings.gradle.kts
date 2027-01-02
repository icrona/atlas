// The Gradle build is rooted at the repository root, so that every Java service can read contracts/.
rootProject.name = "atlas"

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

include("ledger")
project(":ledger").projectDir = file("services/ledger")
