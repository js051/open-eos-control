import groovy.json.JsonOutput
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val developmentSigningEnvironment = mapOf(
    "storeFile" to providers.environmentVariable("OEC_ANDROID_SIGNING_STORE_FILE").orNull,
    "storePassword" to providers.environmentVariable("OEC_ANDROID_SIGNING_STORE_PASSWORD").orNull,
    "keyAlias" to providers.environmentVariable("OEC_ANDROID_SIGNING_KEY_ALIAS").orNull,
    "keyPassword" to providers.environmentVariable("OEC_ANDROID_SIGNING_KEY_PASSWORD").orNull,
)
val developmentSigningEnabled = developmentSigningEnvironment.values.all { !it.isNullOrBlank() }
if (!developmentSigningEnabled && developmentSigningEnvironment.values.any { !it.isNullOrBlank() }) {
    throw GradleException("Android development signing requires all OEC_ANDROID_SIGNING_* values.")
}

// One shared *test* runtime contract. This does not configure the Android application.
val unitRuntimeProfileFile = rootProject.file("gradle/unit-test-runtime.properties")
val unitRuntimeEntries = unitRuntimeProfileFile.readLines().map(String::trim)
    .filter { it.isNotEmpty() && !it.startsWith("#") }
    .map { line ->
        val fields = line.split("=", limit = 2)
        check(fields.size == 2 && fields[0].isNotBlank()) { "Invalid unit-runtime property." }
        fields[0].trim() to fields[1].trim()
    }
val unitRuntimeProfile = unitRuntimeEntries.toMap()
check(unitRuntimeEntries.size == unitRuntimeProfile.size) { "Duplicate unit-runtime property." }
check(unitRuntimeProfile.keys == setOf(
    "schema", "java.major", "assertions", "kotlinx.coroutines.debug", "kotlinx.coroutines.stacktrace.recovery",
)) { "Missing or unknown unit-runtime property." }
check(unitRuntimeProfile["schema"] == "1" && unitRuntimeProfile["java.major"] == "17" &&
    unitRuntimeProfile["assertions"] == "enabled" && unitRuntimeProfile["kotlinx.coroutines.debug"] == "on" &&
    unitRuntimeProfile["kotlinx.coroutines.stacktrace.recovery"] == "true") {
    "Unsupported unit-runtime semantics; do not silently weaken the contract."
}
fun unitRuntimeSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

// Explicit flat fixture manifests preserve existing loader names and exclude documentation by construction.
val unitContractFixtures = listOf(
    "../../contracts/media-delivery/v1/outcome-vectors.json",
    "../../contracts/media-type/v1/media-type-vectors.json",
    "../../contracts/media-date-review/v1/date-review-vectors.json",
    "../../contracts/capture-review-evidence/v1/review-evidence-vectors.json",
    "../../contracts/live-view-lut/v1/numeric-vectors.json",
    "../../contracts/lut-import/v1/utf8-vectors.json",
    "../../contracts/jpeg-original/v1/jpeg-original-vectors.json",
    "../../contracts/media-mutation/v1/media-mutation-vectors.json",
    "../../contracts/media-mutation/v1/media-mutation-eligibility-vectors.json",
    "../../contracts/media-upload/v1/upload-outcome-vectors.json",
    "../../contracts/media-delete/v1/delete-outcome-vectors.json",
    "../../contracts/capture-configuration/v1/capture-configuration-vectors.json",
    "../../contracts/capture-configuration/v1/exact-value-vectors.json",
    "../../contracts/shooting-setting/v1/shooting-setting-vectors.json",
    "../../contracts/maintenance-lifecycle/v1/maintenance-vectors.json",
    "../../contracts/recording-lifecycle/v1/recording-vectors.json",
    "../../contracts/liveview-lifecycle/v1/liveview-vectors.json",
    "../../contracts/rtp-presentation/v1/monitor-vectors.json",
    "../../contracts/connection-lifecycle/v1/session-creation-rejection-vectors.json",
)
val androidContractFixtures = listOf(
    "../../contracts/live-view-lut/v1/numeric-vectors.json",
    "../../contracts/lut-import/v1/utf8-vectors.json",
    "../../contracts/jpeg-original/v1/jpeg-original-vectors.json",
)
fun checkContractFixtures(paths: List<String>) {
    check(paths.map { file(it).name }.distinct().size == paths.size) { "Duplicate flat contract fixture filename." }
    paths.forEach { check(file(it).isFile) { "Missing contract fixture: $it" } }
}
val unitContractDirectory = layout.buildDirectory.dir("generated/contract-fixtures/unit")
val androidContractDirectory = layout.buildDirectory.dir("generated/contract-fixtures/androidTest")
val prepareUnitContractFixtures = tasks.register<Sync>("prepareUnitContractFixtures") {
    from(unitContractFixtures.map { file(it) })
    from(unitRuntimeProfileFile)
    into(unitContractDirectory)
    duplicatesStrategy = DuplicatesStrategy.FAIL
    doFirst { checkContractFixtures(unitContractFixtures) }
}
val prepareAndroidContractFixtures = tasks.register<Sync>("prepareAndroidContractFixtures") {
    from(androidContractFixtures.map { file(it) })
    into(androidContractDirectory)
    duplicatesStrategy = DuplicatesStrategy.FAIL
    doFirst { checkContractFixtures(androidContractFixtures) }
}

android {
    namespace = "dev.openeos.control"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.openeos.control"
        minSdk = 26
        targetSdk = 35
        versionCode = 29
        versionName = "0.13.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val developmentSigningConfig = if (developmentSigningEnabled) {
        signingConfigs.create("development") {
            storeFile = file(developmentSigningEnvironment.getValue("storeFile")!!)
            storePassword = developmentSigningEnvironment.getValue("storePassword")
            keyAlias = developmentSigningEnvironment.getValue("keyAlias")
            keyPassword = developmentSigningEnvironment.getValue("keyPassword")
        }
    } else {
        null
    }

    buildTypes {
        debug {
            if (providers.gradleProperty("localDebugApplicationIdSuffix").orNull == "true") {
                applicationIdSuffix = ".debug"
            }
            developmentSigningConfig?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // A skipped or crashed custom registry must fail the quality gate.
        fatal += setOf("ObsoleteLintCustomCheck", "LintError")
    }

    buildFeatures {
        compose = true
    }

    // Sync uses standard CopySpec filtering. Android SourceDirectorySet exclude APIs are not assumed.
    sourceSets.getByName("test").resources.srcDir(unitContractDirectory)
    sourceSets.getByName("androidTest").assets.srcDir(androidContractDirectory)

}

// Both fixture outputs must exist before Android's variant merge/resource tasks start.
tasks.named("preBuild") { dependsOn(prepareUnitContractFixtures, prepareAndroidContractFixtures) }

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":camera-import-contract"))
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("com.composables:icons-lucide-android:2.2.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.media3:media3-extractor:1.8.1")
    implementation("androidx.media3:media3-exoplayer:1.8.1")
    implementation("androidx.media3:media3-ui:1.8.1")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")

    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestUtil("androidx.test.services:test-services:1.5.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20240303")
}

// Gradle's built-in FULL formatter omits suppressed exceptions, including the original
// failure carried by kotlinx-coroutines-test's UncaughtExceptionsBeforeTest. Preserve the
// Throwable's complete hierarchy for failed tests only; no test or gate is changed.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.file(unitRuntimeProfileFile)
    enableAssertions = unitRuntimeProfile.getValue("assertions") == "enabled"
    systemProperty("kotlinx.coroutines.debug", unitRuntimeProfile.getValue("kotlinx.coroutines.debug"))
    systemProperty("kotlinx.coroutines.stacktrace.recovery", unitRuntimeProfile.getValue("kotlinx.coroutines.stacktrace.recovery"))
    if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
        // Robolectric downloads Android runtimes outside Gradle's dependency resolver.
        systemProperty("robolectric.dependency.repo.url", providers.gradleProperty("openEosCentralMirror").get())
        systemProperty("maven.repo.local", gradle.gradleUserHomeDir.resolve("caches/robolectric"))
    }
    // Existing CI runs this standard task. A supplemental JVM cannot label itself Gradle acceptance.
    val unitVariant = Regex("test(.+)UnitTest").matchEntire(name)?.groupValues?.get(1)
    if (unitVariant != null) {
        val variant = unitVariant.replaceFirstChar { it.lowercaseChar() }
        val manifest = layout.buildDirectory.file("tmp/$name/runtime-contract.json")
        systemProperty("oec.gradle.runtimeManifest", manifest.get().asFile.absolutePath)
        doFirst {
            val launcher = javaLauncher.get().metadata
            check(launcher.languageVersion.asInt() == unitRuntimeProfile.getValue("java.major").toInt()) {
                "Formal unit tests require Java 17; this task does not install a JDK."
            }
            val artifacts = configurations.getByName("${variant}UnitTestRuntimeClasspath")
                .resolvedConfiguration.resolvedArtifacts.sortedBy { it.moduleVersion.id.toString() + ":" + it.name }
                .map { artifact -> mapOf(
                    "coordinate" to artifact.moduleVersion.id.toString(),
                    "file" to artifact.file.name,
                    "sha256" to unitRuntimeSha256(artifact.file),
                ) }
            val receipt = mapOf(
                "schema" to 1, "entrypoint" to ":app:$name",
                "profile_sha256" to unitRuntimeSha256(unitRuntimeProfileFile),
                "java_major" to launcher.languageVersion.asInt(), "java_runtime" to launcher.javaRuntimeVersion,
                "java_vendor" to launcher.vendor, "assertions_enabled" to enableAssertions,
                "system_properties" to mapOf(
                    "kotlinx.coroutines.debug" to systemProperties["kotlinx.coroutines.debug"].toString(),
                    "kotlinx.coroutines.stacktrace.recovery" to systemProperties["kotlinx.coroutines.stacktrace.recovery"].toString(),
                ),
                "runtime_artifacts" to artifacts,
            )
            manifest.get().asFile.apply { parentFile.mkdirs(); writeText(JsonOutput.toJson(receipt) + "\n") }
        }
    }
    addTestListener(object : org.gradle.api.tasks.testing.TestListener {
        override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) = Unit
        override fun afterSuite(suite: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) = Unit
        override fun beforeTest(test: org.gradle.api.tasks.testing.TestDescriptor) = Unit
        override fun afterTest(test: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
            if (result.resultType == org.gradle.api.tasks.testing.TestResult.ResultType.FAILURE) {
                result.exceptions.forEach { logger.error(it.stackTraceToString()) }
            }
        }
    })
}
