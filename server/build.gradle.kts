import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Dulcet Server: Dulcet's own OpenSubsonic server (spec §29). A plain JVM application; it shares
// the build and the license with the client but never depends on :core, and nothing in the client
// depends on it.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.licensee)
    application
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

application {
    mainClass.set("com.legitimateapps.dulcet.server.MainKt")
    applicationName = "dulcet-server"
}

dependencies {
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.sqlite.jdbc)
    implementation(libs.slf4j.simple)
    implementation("at.favre.lib:bcrypt:0.10.2")

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlinx.coroutines.test)
}

licensee {
    allow("Apache-2.0")
    allow("MIT")
    allowUrl("https://opensource.org/license/mit")
}

// The names a mistyped search has to find are one table for the apps and the server (spec §18.1).
// It is only text, so the server's tests compile the core's copy instead of depending on the core.
val sharedSearchCases by tasks.registering(Sync::class) {
    from(rootProject.file("core/src/commonTest/kotlin/com/legitimateapps/dulcet/core/SearchTypoCases.kt"))
    into(layout.buildDirectory.dir("generated/shared-test-cases"))
}
kotlin.sourceSets.test { kotlin.srcDir(sharedSearchCases) }

tasks.test {
    useJUnitPlatform()
    // Whole test classes run side by side, each process with its own database and ports. Half of
    // Gradle's workers (--max-workers, else the processors), so a small runner is not asked for five servers at once.
    maxParallelForks = (providers.environmentVariable("DULCET_TEST_PROCESSES").orNull?.toIntOrNull()
        ?: (gradle.startParameter.maxWorkerCount / 2)).coerceIn(1, 5)
    // Tests make their own folders with createTempDirectory. They live here so a run leaves nothing
    // behind, and the next run clears what a failed one kept.
    val scratch = layout.buildDirectory.dir("tmp/test-scratch").get().asFile
    systemProperty("java.io.tmpdir", scratch.path)
    doFirst { scratch.deleteRecursively(); scratch.mkdirs() }
    doLast { scratch.deleteRecursively() }
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
}

tasks.processResources {
    from(rootProject.file("docs/dulcet-api/mcp-tools.json")) {
        into("dulcet-api")
    }
    from(rootProject.file("docs/dulcet-api/openapi.yaml")) {
        into("dulcet-api")
    }
}
