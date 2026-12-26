import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    id("org.jetbrains.compose")
    id("com.android.application")
}

/** The only place with the version: for the APK, the dist folder and the app's own screen. */
val appVersion = "0.12.1"
val versionSource by tasks.registering {
    val v = appVersion; val dir = layout.buildDirectory.dir("generated/version")
    inputs.property("version", v); outputs.dir(dir)
    doLast { dir.get().file("Version.kt").asFile.writeText("package org.sstvcenter.app\n\nconst val APP_VERSION = \"$v\"\n") }
}

kotlin {
    androidTarget { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }
    jvm("desktop") { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }
    sourceSets {
        // both targets are JVMs: the shared code is compiled into each, with java.* and :core at hand
        val androidMain by getting { kotlin.srcDir("src/shared/kotlin"); kotlin.srcDir(versionSource) }
        val desktopMain by getting { kotlin.srcDir("src/shared/kotlin"); kotlin.srcDir(versionSource) }
        for (s in listOf(androidMain, desktopMain)) s.dependencies {
            implementation(project(":core"))
            implementation(compose.runtime); implementation(compose.foundation); implementation(compose.material3); implementation(compose.ui)
        }
        androidMain.dependencies { implementation("androidx.activity:activity-compose:1.11.0") }
        desktopMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation("com.fazecast:jSerialComm:2.11.4")
            implementation("com.googlecode.soundlibs:jorbis:0.0.17.4")
            implementation("com.googlecode.soundlibs:jlayer:1.0.1.4")
            implementation("io.github.jaredmdobson:concentus:1.0.2")
        }
        val desktopTest by getting { dependencies { implementation(kotlin("test")) } }
    }
}

tasks.withType<Test>().configureEach { testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }

android {
    namespace = "org.sstvcenter.app"
    compileSdk = 36
    defaultConfig { applicationId = "org.sstvcenter.app"; minSdk = 26; targetSdk = 36; versionCode = 19; versionName = appVersion }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    lint { checkReleaseBuilds = false }
}

compose.desktop {
    application {
        mainClass = "org.sstvcenter.app.MainKt"
        nativeDistributions {
            // outside build/, so that a rebuild leaves the running version alone
            outputBaseDir = rootProject.layout.projectDirectory.dir("../dist/$appVersion")
            targetFormats(TargetFormat.Msi)
            packageName = "SSTV Center"; packageVersion = "1.0.0"
            modules("java.net.http", "jdk.crypto.ec")
        }
    }
}
