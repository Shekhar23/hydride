import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Demo only: keys are read from local.properties (git-ignored) into BuildConfig.
// A production app should call a backend proxy instead of embedding provider keys.
val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun localProperty(name: String, default: String = "") = localProperties.getProperty(name, default)

android {
    namespace = "dev.hydride.sample"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "dev.hydride.sample"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        buildConfigField("String", "ANTHROPIC_API_KEY", "\"${localProperty("anthropic.apiKey")}\"")
        buildConfigField("String", "OPENAI_API_KEY", "\"${localProperty("openai.apiKey")}\"")
        buildConfigField("String", "OPENAI_MODEL", "\"${localProperty("openai.model")}\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }
}

dependencies {
    implementation(project(":hydride-gemini-nano"))
    implementation(project(":hydride-anthropic"))
    implementation(project(":hydride-openai"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    debugImplementation(libs.compose.ui.tooling)
}
