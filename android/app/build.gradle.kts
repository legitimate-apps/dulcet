import com.android.build.api.dsl.ApplicationExtension

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose.compiler)
}

extensions.configure<ApplicationExtension> {
    namespace = "com.legitimateapps.dulcet"
    compileSdk = libs.versions.android.compile.sdk.get().toInt()

    defaultConfig {
        applicationId = "com.legitimateapps.dulcet"
        minSdk = libs.versions.android.min.sdk.get().toInt()
        targetSdk = libs.versions.android.target.sdk.get().toInt()
        // A published build says its number, so that a newer one is told from an older one: -Pdulcet.versionCode=…
        versionCode = providers.gradleProperty("dulcet.versionCode").orNull?.toInt() ?: 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "channel"
    productFlavors {
        create("dev") {
            dimension = "channel"
            applicationIdSuffix = ".dev"
            manifestPlaceholders["linkScheme"] = "dulcet-dev"
            versionNameSuffix = "-dev"
        }
        create("prod") {
            dimension = "channel"
            manifestPlaceholders["linkScheme"] = "dulcet"
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        animationsDisabled = true
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":android:shared"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.glance.appwidget)
    implementation(libs.media3.session)
    // Reads the square code on a new television. It works without any Google service on the phone.
    implementation(libs.zxing.core)

    debugImplementation(libs.androidx.compose.ui.tooling)

    // JVM unit tests for the channel split. These run on the host, not a device, so `kotlin("test")`
    // is enough and no instrumentation dependency is involved.
    // `kotlin("test")` alone does not resolve for an Android unit-test variant: it needs an explicit
    // framework binding, and without one `kotlin.test.Test` is an unresolved reference at compile
    // time. `test-junit` supplies the JUnit4 binding these variants actually run on.
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.glance.appwidget.testing)
    testImplementation(libs.media3.session)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.work.runtime)
    testImplementation(libs.androidx.work.testing)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.media3.session)
    androidTestImplementation(libs.androidx.work.runtime)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}

// Live search and library lifecycle proofs run only inside the disposable-server workflow.
// The broad core-build task excludes them; selecting live mode with no server fails in setup.
val productionSearchConformance = providers.gradleProperty("dulcet.productionSearchConformance").isPresent
val discoverWishlistConformance = providers.gradleProperty("dulcet.discoverWishlistConformance").isPresent
tasks.withType<Test>().configureEach {
    if (discoverWishlistConformance) {
        // Enable the disposable-fixture class without narrowing the caller's --tests selection.
        outputs.upToDateWhen { false }
        usesService(gradle.sharedServices.registrations.getByName("disposableServerAccount").service)
    }
    if (!discoverWishlistConformance) filter { excludeTestsMatching("*PhoneWishlistIntegrationTest") }
    if (productionSearchConformance) {
        filter { includeTestsMatching("*ProductionSearchAppConformanceTest"); includeTestsMatching("*ProductionLibraryReaderAppConformanceTest") }
        outputs.upToDateWhen { false }
        usesService(gradle.sharedServices.registrations.getByName("disposableServerAccount").service)
    } else {
        filter { excludeTestsMatching("*ProductionSearchAppConformanceTest"); excludeTestsMatching("*ProductionLibraryReaderAppConformanceTest") }
    }
    maxParallelForks = 1
}
extensions.configure<ApplicationExtension> {
    sourceSets.getByName("test").kotlin.srcDir(rootProject.file("android/search-conformance"))
    // Emulator playback proofs, shared with the TV app. They require the disposable server and
    // fail, never skip, without it (see DisposableServerProbe).
    sourceSets.getByName("androidTest").kotlin.srcDir(rootProject.file("android/emulator-conformance"))
    sourceSets.getByName("androidTest").kotlin.srcDir(rootProject.file("android/compose-proof-support"))
}

// A failing test must say WHY in the console. Gradle's default console format is SHORT, which
// prints only "java.lang.AssertionError at File.kt:109": the assertion message survives only in
// the JUnit XML, so reading a red CI run meant downloading an artifact. FULL prints the message,
// the causes and the stack (truncated at the test entry point). Failures only, and no standard
// streams, so a green run's log is unchanged. AbstractTestTask, not Test, where Kotlin/Native
// test tasks exist too (see core-conformance/build.gradle.kts for that trap).
tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
}
