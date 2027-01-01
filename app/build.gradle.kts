// SPDX-License-Identifier: AGPL-3.0-or-later
import java.security.KeyStore
import java.security.MessageDigest

plugins {
    id("com.android.application") version "8.13.1"
    id("org.jetbrains.kotlin.android") version "2.2.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21"
}

// Only the optimized variant accepts an external signing identity.
val optimizedStore = providers.gradleProperty("coda.optimized.storeFile").orNull?.let { rootProject.file(it) }
val optimizedPassword = providers.gradleProperty("coda.optimized.storePassword").orNull
val optimizedAlias = providers.gradleProperty("coda.optimized.keyAlias").orNull
val optimizedKeyPassword = providers.gradleProperty("coda.optimized.keyPassword").orNull ?: optimizedPassword
val optimizedFingerprint = providers.gradleProperty("coda.optimized.sha256").orNull
    ?.replace(":", "")?.trim()

// Keep the exact revision in local support reports, including builds outside CI.
val diagnosticCommit = runCatching {
    providers.exec {
        workingDir(rootDir)
        commandLine("git", "rev-parse", "--short=12", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().takeIf { it.matches(Regex("[a-f0-9]{12,40}")) }
}.getOrNull() ?: "unknown"

// Keep the binary distribution's license texts in sync with the checked-in originals.
val collectLicenses by tasks.registering(Sync::class) {
    from(rootProject.file("LICENSE"), rootProject.file("NOTICE.md"))
    from(rootProject.file("ThirdPartyNotices")) { into("ThirdPartyNotices") }
    into(layout.buildDirectory.dir("generated/legal/assets/legal"))
}

val nativeAbis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")

android {
    namespace = "org.feoearth.coda"
    compileSdk = 36

    ndkVersion = "27.2.12479018"
    defaultConfig {
        applicationId = "org.feoearth.coda"
        minSdk = 23
        targetSdk = 35
        versionCode = 22
        versionName = "0.1.8-beta.5"
        buildConfigField("String", "COMMIT", "\"$diagnosticCommit\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
            }
        }
        ndk {
            abiFilters += nativeAbis
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging.jniLibs {
        useLegacyPackaging = true
        excludes += "**/libcodaicloud.so"
    }
    sourceSets.named("main") {
        assets.srcDir(layout.buildDirectory.dir("generated/legal/assets"))
        java.srcDir("../third_party/quickjs-wrapper/wrapper-java-src/main/java")
        java.srcDir("../third_party/quickjs-wrapper/wrapper-android-src/java")
    }

    signingConfigs {
        create("optimized") {
            storeFile = optimizedStore
            storePassword = optimizedPassword
            keyAlias = optimizedAlias
            keyPassword = optimizedKeyPassword
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("optimized") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("optimized")
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
        aidl = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

androidComponents.onVariants { variant ->
    // The distribution APK is signed separately, after shrinking and alignment.
    if (variant.buildType == "release") variant.applicationId.set("app.coda.android")
    variant.resValues.put(
        variant.makeResValueKey("string", "shortcut_target_package"),
        variant.applicationId.map { com.android.build.api.variant.ResValue(it, null) },
    )
}

tasks.named("preBuild") { dependsOn(collectLicenses) }

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) }
}

composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose_stability.conf"))
    providers.gradleProperty("coda.composeMetricsDir").orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
        val outDir = File(path)
        metricsDestination.set(outDir)
        reportsDestination.set(outDir)
    }
}

val projectRootPath = rootProject.projectDir.absolutePath
tasks.withType<Test>().configureEach {
    systemProperty("coda.projectDir", projectRootPath)
    systemProperty("coda.runBenchmarks", System.getProperty("coda.runBenchmarks", "false"))
    systemProperty("coda.benchOut", System.getProperty("coda.benchOut", ""))
}

val verifyOptimizedSigning = tasks.register("verifyOptimizedSigning") {
    group = "verification"
    doLast {
        val store = optimizedStore
        val password = optimizedPassword
        val alias = optimizedAlias
        val expected = optimizedFingerprint
        if (store == null || !store.isFile || password.isNullOrEmpty() || alias.isNullOrBlank() ||
            expected == null || !expected.matches(Regex("[0-9A-Fa-f]{64}"))) {
            throw GradleException("Configure coda.optimized signing properties before packaging an Optimized APK.")
        }
        val keys = KeyStore.getInstance(store, password.toCharArray())
        val certificate = keys.getCertificate(alias)
        if (certificate == null || !keys.isKeyEntry(alias)) {
            throw GradleException("Missing optimized signing key.")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { "%02x".format(it) }
        if (!digest.equals(expected, ignoreCase = true)) {
            throw GradleException("Unexpected optimized signing certificate.")
        }
    }
}

tasks.matching {
    it.name in setOf("assembleOptimized", "packageOptimized", "bundleOptimized", "validateSigningOptimized")
}.configureEach {
    dependsOn(verifyOptimizedSigning)
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("net.sourceforge.streamsupport:android-retrofuture:1.7.4")
    implementation(platform("androidx.compose:compose-bom:2025.11.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.window:window:1.4.0")
    implementation("androidx.car.app:app:1.7.0")
    // Installs the baseline profiles bundled by Compose/Media3 for sideloaded APKs (faster cold start).
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    // AndroidX publishes constraints for the entire Lifecycle family.
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-process")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("dev.chrisbanes.haze:haze:1.6.10")
    implementation("io.github.kyant0:backdrop:1.0.1")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    implementation("io.coil-kt.coil3:coil-compose:3.2.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.2.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.browser:browser:1.9.0")
    implementation(platform("com.squareup.okhttp3:okhttp-bom:4.12.1"))
    implementation("com.squareup.okhttp3:okhttp")
    implementation("com.squareup.okhttp3:okhttp-tls")
    // HTTP/1 framing for explicitly authorized source sockets only. Android cleartext stays off.
    implementation("org.apache.httpcomponents.core5:httpcore5:5.4.4")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    testImplementation("androidx.media:media:1.8.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.vaadin.external.google:android-json:0.0.20131108.vaadin1")
    // 4.18 dropped Marshmallow. Keep the current runner for the main suite.
    val robolectric = if (providers.gradleProperty("coda.testMarshmallow").orNull == "true") "4.16.1" else "4.18.1"
    testImplementation("org.robolectric:robolectric:$robolectric")
    androidTestImplementation("androidx.test:runner:1.7.0")
}

val hostQuickJs = tasks.register<Exec>("hostQuickJs") {
    val source = rootProject.file("quickjs/host")
    val output = layout.buildDirectory.dir("host-quickjs")
    inputs.dir(rootProject.file("third_party/quickjs-wrapper/native"))
    inputs.dir(source)
    outputs.dir(output)
    commandLine(
        "cmake", "-S", source.absolutePath, "-B", output.get().asFile.absolutePath,
        "-DCMAKE_BUILD_TYPE=Release",
    )
    doLast {
        exec {
            commandLine("cmake", "--build", output.get().asFile.absolutePath, "--parallel")
        }
    }
}

tasks.withType<Test>().configureEach {
    val library = layout.buildDirectory.file("host-quickjs/libquickjs-java-wrapper.so")
    dependsOn(hostQuickJs)
    systemProperty("coda.quickjs.library", library.get().asFile.absolutePath)
}

val hostBeatNet = tasks.register<Exec>("hostBeatNet") {
    val source = file("src/main/cpp/beatnet")
    val output = layout.buildDirectory.dir("host-beatnet")
    inputs.dir(source)
    outputs.dir(output)
    environment("JAVA_HOME", System.getProperty("java.home"))
    commandLine("cmake", "-S", source.absolutePath, "-B", output.get().asFile.absolutePath,
        "-DCMAKE_BUILD_TYPE=Release")
    doLast {
        exec { commandLine("cmake", "--build", output.get().asFile.absolutePath, "--parallel") }
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(hostBeatNet)
    systemProperty("java.library.path", layout.buildDirectory.dir("host-beatnet").get().asFile.absolutePath)
    inputs.file(layout.buildDirectory.file("host-beatnet/libcoda-beatnet.so"))
    inputs.property("mixRecordings", providers.environmentVariable("CODA_MIX_RECORDINGS").orElse(""))
}
