import org.gradle.api.tasks.OutputDirectory
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.cyclonedx)
    id("jacoco")
}

class RoomSchemaArgProvider(
    @get:OutputDirectory
    val schemaDir: File
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> = listOf("room.schemaLocation=${schemaDir.path}")
}

android {
    namespace = "com.roadlens.app"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.roadlens.app"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "MODEL_VERSION", "\"yolo11n-v1.0\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            enableUnitTestCoverage = true
            enableAndroidTestCoverage = true
        }
        create("isolatedTest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".isolatedtest"
            matchingFallbacks += listOf("debug")
            enableUnitTestCoverage = true
            enableAndroidTestCoverage = true
        }
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    testBuildType = "isolatedTest"
    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
        packaging {
            resources {
                excludes += "/META-INF/{AL2.0,LGPL2.1}"
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

configurations.named("isolatedTestImplementation") {
    extendsFrom(configurations.getByName("debugImplementation"))
}

ksp {
    arg(RoomSchemaArgProvider(File(projectDir, "schemas")))
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)

    // ONNX Runtime for AI inference
    implementation(libs.onnxruntime.android)

    // Room SQLite Persistence
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // CameraX Live Scan
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    // GPS Location Services
    implementation(libs.play.services.location)

    // MapLibre Native Android
    implementation(libs.maplibre.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.kotlinx.coroutines.test)

    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

tasks.named<org.cyclonedx.gradle.CyclonedxDirectTask>("cyclonedxDirectBom") {
    includeConfigs.set(listOf("releaseRuntimeClasspath"))
    jsonOutput.set(layout.buildDirectory.file("reports/cyclonedx/roadlens-sbom.cdx.json"))
    xmlOutput.set(layout.buildDirectory.file("reports/cyclonedx/roadlens-sbom.cdx.xml"))
    includeLicenseText.set(false)
}

tasks.register<JacocoReport>("jacocoTestReport") {
    group = "verification"
    description = "Generates JaCoCo coverage report for isolatedTest unit tests."
    dependsOn("testIsolatedTestUnitTest")

    reports {
        xml.required.set(true)
        html.required.set(true)
        html.outputLocation.set(layout.buildDirectory.dir("reports/jacoco/jacocoTestReport/html"))
    }

    val coverageExclusions = listOf(
        "**/R.class",
        "**/R$*.class",
        "**/BuildConfig.*",
        "**/Manifest*.*",
        "**/*Test*.*",
        "android/**/*.*",
        // Room generated code (DAOs, DB implementations)
        "**/*_Impl*.*",
        "**/*Dao_Impl*.*",
        "**/*Database_Impl*.*",
        // Synthetic Compose singletons and Kotlin internal compiler artifacts
        "**/*ComposableSingletons*.*",
        "**/*\$WhenMappings*.*"
    )

    val kotlinIsolatedTestClasses = fileTree(layout.buildDirectory.dir("intermediates/built_in_kotlinc/isolatedTest/compileIsolatedTestKotlin/classes")) {
        exclude(coverageExclusions)
    }
    val javaIsolatedTestClasses = fileTree(layout.buildDirectory.dir("intermediates/javac/isolatedTest/compileIsolatedTestJavaWithJavac/classes")) {
        exclude(coverageExclusions)
    }

    sourceDirectories.setFrom(files("$projectDir/src/main/java"))
    classDirectories.setFrom(files(kotlinIsolatedTestClasses, javaIsolatedTestClasses))
    executionData.setFrom(fileTree(layout.buildDirectory) {
        include(
            "outputs/unit_test_code_coverage/isolatedTestUnitTest/testIsolatedTestUnitTest.exec",
            "jacoco/testIsolatedTestUnitTest.exec"
        )
    })

    doLast {
        val xmlReport = reports.xml.outputLocation.get().asFile
        if (xmlReport.exists()) {
            val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            val doc = dbf.newDocumentBuilder().parse(xmlReport)
            val counters = doc.getElementsByTagName("counter")
            println("\n" + "=".repeat(45))
            println("       ROADLENS UNIT TEST COVERAGE")
            println("=".repeat(45))
            for (i in 0 until counters.length) {
                val node = counters.item(i)
                if (node.parentNode.nodeName == "report") {
                    val type = node.attributes.getNamedItem("type").nodeValue
                    val missed = node.attributes.getNamedItem("missed").nodeValue.toInt()
                    val covered = node.attributes.getNamedItem("covered").nodeValue.toInt()
                    val total = missed + covered
                    val pct = if (total > 0) (covered.toDouble() / total) * 100 else 0.0
                    println(String.format("%-15s : %6.2f%% (%d / %d)", type, pct, covered, total))
                }
            }
            println("=".repeat(45) + "\n")
        }
    }
}

tasks.register<JacocoReport>("jacocoCombinedReport") {
    group = "verification"
    description = "Generates combined JaCoCo coverage report for unit tests and isolatedTest instrumented tests."
    dependsOn("testIsolatedTestUnitTest", "connectedIsolatedTestAndroidTest")

    reports {
        xml.required.set(true)
        html.required.set(true)
        html.outputLocation.set(layout.buildDirectory.dir("reports/jacoco/jacocoCombinedReport/html"))
    }

    val coverageExclusions = listOf(
        "**/R.class",
        "**/R$*.class",
        "**/BuildConfig.*",
        "**/Manifest*.*",
        "**/*Test*.*",
        "android/**/*.*",
        "**/*_Impl*.*",
        "**/*Dao_Impl*.*",
        "**/*Database_Impl*.*",
        "**/*ComposableSingletons*.*",
        "**/*\$WhenMappings*.*"
    )

    val kotlinIsolatedTestClasses = fileTree(layout.buildDirectory.dir("intermediates/built_in_kotlinc/isolatedTest/compileIsolatedTestKotlin/classes")) {
        exclude(coverageExclusions)
    }
    val javaIsolatedTestClasses = fileTree(layout.buildDirectory.dir("intermediates/javac/isolatedTest/compileIsolatedTestJavaWithJavac/classes")) {
        exclude(coverageExclusions)
    }

    sourceDirectories.setFrom(files("$projectDir/src/main/java"))
    classDirectories.setFrom(files(kotlinIsolatedTestClasses, javaIsolatedTestClasses))

    val unitTestExecFiles = fileTree(layout.buildDirectory) {
        include(
            "outputs/unit_test_code_coverage/isolatedTestUnitTest/testIsolatedTestUnitTest.exec",
            "jacoco/testIsolatedTestUnitTest.exec"
        )
    }
    val instrumentedTestEcFiles = fileTree(layout.buildDirectory) {
        include("outputs/code_coverage/isolatedTestAndroidTest/connected/**/*.ec")
    }

    executionData.setFrom(unitTestExecFiles + instrumentedTestEcFiles)

    doFirst {
        val ecFiles = instrumentedTestEcFiles.files
        if (ecFiles.isEmpty()) {
            throw GradleException("No Android instrumented coverage data (.ec) found. connectedIsolatedTestAndroidTest must execute on a connected device or emulator before generating jacocoCombinedReport.")
        }
        val execFiles = unitTestExecFiles.files
        if (execFiles.isEmpty()) {
            throw GradleException("No JVM unit test coverage data (.exec) found. testIsolatedTestUnitTest must execute before generating jacocoCombinedReport.")
        }
        if (kotlinIsolatedTestClasses.files.isEmpty()) {
            throw GradleException("No compiled isolatedTest Kotlin classes found for jacocoCombinedReport.")
        }
    }

    doLast {
        val xmlReport = reports.xml.outputLocation.get().asFile
        if (xmlReport.exists()) {
            val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            val doc = dbf.newDocumentBuilder().parse(xmlReport)
            val counters = doc.getElementsByTagName("counter")
            println("\n" + "=".repeat(45))
            println("       ROADLENS COMBINED TEST COVERAGE")
            println("=".repeat(45))
            for (i in 0 until counters.length) {
                val node = counters.item(i)
                if (node.parentNode.nodeName == "report") {
                    val type = node.attributes.getNamedItem("type").nodeValue
                    val missed = node.attributes.getNamedItem("missed").nodeValue.toInt()
                    val covered = node.attributes.getNamedItem("covered").nodeValue.toInt()
                    val total = missed + covered
                    val pct = if (total > 0) (covered.toDouble() / total) * 100 else 0.0
                    println(String.format("%-15s : %6.2f%% (%d / %d)", type, pct, covered, total))
                }
            }
            println("=".repeat(45) + "\n")
        }
    }
}


