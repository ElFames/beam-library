plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    alias(libs.plugins.kotlinSerialization)
}

/*
 * Beam: transporte P2P cifrado entre dispositivos de la misma red, relación N:N
 * Ver BEAM.md.
 */
tasks.withType<Test>().configureEach { maxHeapSize = "128m" }

kotlin {
    // expect/actual class (BeamCrypto, BeamPrivateKey, SecureChannel): todavía Beta.
    targets.configureEach {
        compilations.configureEach {
            compileTaskProvider.configure {
                compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }
            }
        }
    }

    jvm()

    androidLibrary {
        namespace = "es.fames.beam"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
    }

    // CryptoKit es Swift-only: native/ios/BeamCryptoKit.swift se compila aparte (build.sh) y se
    // conecta por cinterop; el .a queda dentro del klib (staticLibraries en el .def).
    val iosNativeDir = layout.projectDirectory.dir("native/ios")
    val buildCryptoKit = tasks.register<Exec>("buildBeamCryptoKit") {
        inputs.file(iosNativeDir.file("BeamCryptoKit.swift"))
        inputs.file(iosNativeDir.file("build.sh"))
        outputs.dir(iosNativeDir.dir("build"))
        workingDir(iosNativeDir)
        commandLine("./build.sh")
    }
    fun sdkPath(sdkName: String): String =
        providers.exec { commandLine("xcrun", "--sdk", sdkName, "--show-sdk-path") }
            .standardOutput.asText.get().trim()

    val iosTargets = listOf(
        iosArm64() to Pair("iosArm64", "iphoneos"),
        iosSimulatorArm64() to Pair("iosSimulatorArm64", "iphonesimulator"),
        // Simulador en Mac Intel.
        iosX64() to Pair("iosX64", "iphonesimulator"),
    )
    iosTargets.forEach { (target, info) ->
        val (buildDirName, sdkName) = info
        val artifactDir = iosNativeDir.dir("build/$buildDirName")
        target.compilations.getByName("main") {
            cinterops.create("beamCryptoKit") {
                defFile(iosNativeDir.file("BeamCryptoKit.def"))
                compilerOpts("-I${artifactDir.asFile.absolutePath}")
                extraOpts("-libraryPath", artifactDir.asFile.absolutePath)
                tasks.named(interopProcessingTaskName) {
                    dependsOn(buildCryptoKit)
                    inputs.dir(artifactDir).withPropertyName("beamCryptoKitArtifacts")
                }
            }
        }
        // El runtime de Swift (para los binarios de test de este módulo).
        target.binaries.all {
            linkerOpts("-L${sdkPath(sdkName)}/usr/lib/swift")
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }

        // Android y Desktop (ambos JVM): motor de transporte/cripto con java.net/javax.crypto.
        val jvmCommon by creating { dependsOn(commonMain.get()) }
        val iosMain by creating { dependsOn(commonMain.get()) }
        iosTargets.forEach { (target, _) ->
            getByName("${target.name}Main").dependsOn(iosMain)
            getByName("${target.name}Test").dependsOn(commonTest.get())
        }
        androidMain { dependsOn(jvmCommon) }
        jvmMain {
            dependsOn(jvmCommon)
            dependencies {
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.jna) // permiso de Grabación de pantalla en macOS
            }
        }
    }
}
