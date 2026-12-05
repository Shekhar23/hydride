plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.maven.publish)
}

android {
    namespace = "dev.hydride.nano"
    compileSdk = 36

    defaultConfig {
        // AICore / ML Kit GenAI floor.
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":hydride-core"))
    implementation(libs.mlkit.genai.prompt)
}

mavenPublishing {
    publishToMavenCentral()
    // Local and JitPack builds have no signing key; Maven Central releases do.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
    coordinates(artifactId = "hydride-gemini-nano")
}
