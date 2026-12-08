import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Single source of truth: the Guardian taxonomy and the protocol schema live in ../shared and are
// copied into the APK's generated assets at build time. Never commit copies under src/.
val sharedDir = rootProject.layout.projectDirectory.dir("../shared")

abstract class CopySharedFiles : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val sources: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        sources.files.forEach { it.copyTo(File(out, it.name), overwrite = true) }
    }
}

// The JVM unit tests read the same taxonomy and protocol schema, plus the parity fixture written
// by tools/gen_parity_fixtures.py from the Python reference.
val copySharedTestResources = tasks.register<CopySharedFiles>("copySharedTestResources") {
    sources.from(
        sharedDir.file("guardian/taxonomy.json"), sharedDir.file("tests/fixtures/parity.json"),
        sharedDir.file("protocol/schema.json"),
    )
    outputDir.set(layout.buildDirectory.dir("generated/sharedTestResources"))
}

// Release signing and version come only from environment variables, set by .github/workflows/release.yml
// from GitHub secrets (see docs/RELEASE.md). Without them a release build is unsigned; debug builds
// never read them and keep the default debug key.
val releaseKeystore: String? = System.getenv("AEVORA_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }

android {
    namespace = "org.aevora.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.aevora.agent"
        minSdk = 33 // Android Keystore Ed25519 needs API 33
        targetSdk = 35
        versionCode = System.getenv("AEVORA_VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("AEVORA_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "0.1.0"
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("AEVORA_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("AEVORA_KEY_ALIAS")
                keyPassword = System.getenv("AEVORA_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    sourceSets {
        getByName("test").resources.srcDir(layout.buildDirectory.dir("generated/sharedTestResources").get().asFile)
    }

    packaging {
        resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    }
}

androidComponents {
    onVariants { variant ->
        val copy = tasks.register<CopySharedFiles>("copy${variant.name.replaceFirstChar { it.uppercase() }}SharedAssets") {
            sources.from(sharedDir.file("guardian/taxonomy.json"), sharedDir.file("protocol/schema.json"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(copy, CopySharedFiles::outputDir)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

tasks.matching { it.name.startsWith("process") && it.name.endsWith("UnitTestJavaRes") }.configureEach {
    dependsOn(copySharedTestResources)
}

tasks.withType<Test>().configureEach {
    dependsOn(copySharedTestResources)
    testLogging {
        events("failed", "skipped")
        exceptionFormat = TestExceptionFormat.FULL
    }
    afterSuite(
        KotlinClosure2<TestDescriptor, TestResult, Unit>({ suite, result ->
            if (suite.className != null) {
                println("SUITE ${suite.className}: ${result.testCount} tests, ${result.failedTestCount} failed, ${result.skippedTestCount} skipped")
            }
        }),
    )
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.okhttp)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.zxing.android.embedded)

    testImplementation(libs.junit)
}
