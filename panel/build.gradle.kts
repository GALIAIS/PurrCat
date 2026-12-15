import com.android.build.api.dsl.ApplicationExtension

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Reuse the exact signing configuration and build identity. No Linux assets or ABI splits.
evaluationDependsOn(":app")
val core = project(":app").extensions.getByType<ApplicationExtension>()
val debugSuffix = core.buildTypes.getByName("debug").applicationIdSuffix.orEmpty()
val corePackage = requireNotNull(core.defaultConfig.applicationId)
android {
    namespace = "com.galiais.panel"
    compileSdk = 36
    defaultConfig {
        applicationId = "$corePackage.panel"
        minSdk = 28
        targetSdk = 35
        versionCode = core.defaultConfig.versionCode
        versionName = core.defaultConfig.versionName
        manifestPlaceholders["corePackage"] = corePackage
    }
    sourceSets.getByName("main").kotlin.directories.add("protocol")
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    for (variant in listOf("debug", "release")) {
        val signing = core.buildTypes.getByName(variant).signingConfig
        val key = signing?.let { signingConfigs.create("panel" + variant) { initWith(it) } }
        buildTypes.getByName(variant) {
            signingConfig = key
            if (variant == "debug") {
                applicationIdSuffix = debugSuffix
                manifestPlaceholders["corePackage"] = corePackage + debugSuffix
                isDebuggable = core.buildTypes.getByName(variant).isDebuggable
            } else {
                isMinifyEnabled = true
                isShrinkResources = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            }
        }
    }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
