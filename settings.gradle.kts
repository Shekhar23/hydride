pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "hydride"

include(
    ":hydride-core",
    ":hydride-anthropic",
    ":hydride-openai",
    ":hydride-gemini-nano",
    ":sample",
)
