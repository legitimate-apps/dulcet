import com.android.build.api.dsl.ApplicationExtension

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose.compiler)
}

extensions.configure<ApplicationExtension> {
    namespace = "com.legitimateapps.dulcet.tv"
    compileSdk = libs.versions.android.compile.sdk.get().toInt()

    defaultConfig {
        applicationId = "com.legitimateapps.dulcet.tv"
        minSdk = libs.versions.android.min.sdk.get().toInt()
        targetSdk = libs.versions.android.target.sdk.get().toInt()
        // A published build says its number, so that a newer one is told from an older one: -Pdulcet.versionCode=…
        versionCode = providers.gradleProperty("dulcet.versionCode").orNull?.toInt() ?: 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose = true
        resValues = true
    }

    // Which phone app the square of Streaming Services opens. Testers get release builds too: -Pdulcet.channel=dev
    buildTypes {
        getByName("debug") { resValue("string", "phone_link_scheme", "dulcet-dev") }
        getByName("release") {
            val testers = providers.gradleProperty("dulcet.channel").orNull == "dev"
            resValue("string", "phone_link_scheme", if (testers) "dulcet-dev" else "dulcet")
        }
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

configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "androidx.compose.material3") {
            throw GradleException(
                "Android TV must use androidx.tv:tv-material without mobile Compose Material3",
            )
        }
    }
}

dependencies {
    implementation(project(":android:shared"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.ui)
    implementation(libs.tv.material)

    debugImplementation(libs.androidx.compose.ui.test.manifest)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.media3.session)
    androidTestImplementation(libs.androidx.work.runtime)
    // The library proof finds screens by their semantics; every key it sends is a real key event.
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(kotlin("test-junit"))
    // The album-play proof binds the production playback service, a Media3 session service.
    testImplementation(libs.media3.session)
    testImplementation(libs.robolectric)
    // The downloaded-title proof runs the production download worker over a test WorkManager.
    testImplementation(libs.androidx.work.runtime)
    testImplementation(libs.androidx.work.testing)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
}

// Live search and library lifecycle proofs run only inside the disposable-server workflow.
// The broad core-build task excludes them; selecting live mode with no server fails in setup.
val productionSearchConformance = providers.gradleProperty("dulcet.productionSearchConformance").isPresent
tasks.withType<Test>().configureEach {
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
    sourceSets.getByName("test").kotlin.srcDir(rootProject.file("android/compose-proof-support"))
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
