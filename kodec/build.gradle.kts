plugins {
    id("ygdrasil.conventions.kmp-library")
    id("ygdrasil.conventions.kmp-publish")
    id("ygdrasil.conventions.kmp-dokka")
}

kotlin {
    sourceSets {
        commonMain.dependencies { api(libs.kotlinx.io.core) }
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}

val native = rootProject.projectDir.resolve("kodec-native")
val checkPython = tasks.register<Exec>("checkPython") {
    workingDir(native)
    commandLine("python3", "tools/python_contract.py")
}
tasks.register<Exec>("prepareNative") {
    dependsOn(checkPython)
    group = "build"
    description = "Fetches the locked native sources. Network access."
    workingDir(native)
    commandLine("python3", "tools/prepare_native.py", "--fetch")
}
val buildNative = tasks.register<Exec>("buildNative") {
    dependsOn(checkPython)
    group = "build"
    description = "Builds libkodec offline after verifying the lock."
    workingDir(native)
    commandLine("python3", "tools/prepare_native.py", "--build")
}
val nativeTest = tasks.register<Exec>("nativeTest") {
    dependsOn(buildNative)
    group = "verification"
    description = "Runs the native tests with CTest."
    commandLine("ctest", "--test-dir", native.resolve("build/native").absolutePath, "--output-on-failure")
}
tasks.named("check") { dependsOn(nativeTest) }
