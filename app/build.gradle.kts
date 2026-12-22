/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
}

// Retain the original manifest for Soong, as in the calendar project.
val standaloneManifest = layout.buildDirectory.file("generated/cn/AndroidManifest.xml")
val prepareStandaloneManifest = tasks.register("prepareStandaloneManifest") {
    val original = layout.projectDirectory.file("src/main/AndroidManifest.xml")
    inputs.file(original)
    outputs.file(standaloneManifest)
    doLast {
        val target = standaloneManifest.get().asFile
        target.parentFile.mkdirs()
        target.writeText(original.asFile.readText().replace(
            "package=\"org.lineageos.recorder\"", ""
        ))
    }
}

android {
    sourceSets.getByName("main").manifest.srcFile(standaloneManifest)
    compileSdk = 37
    namespace = "org.lineageos.recorder"

    defaultConfig {
        applicationId = "cn.ying.Recorder"
        minSdk = 31
        targetSdk = 36
        versionCode = 2
        versionName = "1.2-cn.2"
    }

    buildTypes {
        getByName("release") {
            // Enables code shrinking, obfuscation, and optimization.
            isMinifyEnabled = true

            // Includes the default ProGuard rules files.
            setProguardFiles(
                listOf(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro"
                )
            )
        }
        getByName("debug") {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        // Community translations are incomplete; untranslated strings fall back to English.
        disable += "MissingTranslation"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
        }
    }
}

dependencies {
    // Align versions of all Kotlin components
    implementation(platform("org.jetbrains.kotlin:kotlin-bom:2.1.10"))

    implementation("androidx.activity:activity-ktx:1.7.2")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("com.google.android.material:material:1.9.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // Lifecycle
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-service:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.7.0")

    // Recyclerview
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.recyclerview:recyclerview-selection:1.1.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
}

tasks.named("preBuild") {
    dependsOn(prepareStandaloneManifest)
}

val sharedSigning = rootProject.file("../../tools/release-signing.gradle")
apply(from = if (sharedSigning.isFile) sharedSigning else rootProject.file("tools/release-signing.gradle"))
