import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

@Suppress("DSL_SCOPE_VIOLATION")
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
    alias(libs.plugins.shadowjar)
}

group = "suwayomi.tachidesk"
version = "1.0.0"

repositories {
    mavenCentral()
}

java {
    targetCompatibility = JavaVersion.VERSION_17
    sourceCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(libs.bundles.coroutines)
    implementation(libs.settings.core)
    implementation(libs.appdirs)
    implementation(libs.okhttp)

    // Logging
    implementation(libs.slf4japi)
    implementation(libs.logback)
    implementation(libs.kotlinlogging)

    // UI
    implementation(libs.darklaf)
    implementation(libs.miglayout)

    // Config
    implementation(libs.config)
    implementation(libs.config4k)

    // Test
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.coroutines.test)
}

val MainClass = "suwayomi.tachidesk.launcher.MainKt"
application {
    mainClass.set(MainClass)
}

tasks {
    test {
        useJUnitPlatform()
    }

    withType<KotlinJvmCompile> {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
            freeCompilerArgs.add("-Xcontext-parameters")
        }
    }

    shadowJar {
        manifest {
            attributes(
                "Main-Class" to MainClass,
                "Implementation-Title" to rootProject.name,
                "Implementation-Vendor" to "BetterSuwayomi",
                "Specification-Version" to project.version.toString(),
            )
        }
        archiveBaseName.set(rootProject.name)
        archiveVersion.set("")
        archiveClassifier.set(null as String?)
        destinationDirectory.set(File("$rootDir/build"))
    }
}
