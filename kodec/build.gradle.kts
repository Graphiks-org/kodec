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
    // Offline build of the already-fetched dependency sources (prepare_native never
    // fetches). Skipped when the sources are not prepared yet — a fresh checkout —
    // so `:kodec:jvmTest` degrades to skipped native coverage instead of failing;
    // CI wiring for the fetch belongs to the publishing task (plan 5).
    onlyIf { native.resolve("build/deps").isDirectory }
}
val nativeTest = tasks.register<Exec>("nativeTest") {
    dependsOn(buildNative)
    group = "verification"
    description = "Runs the native tests with CTest."
    commandLine("ctest", "--test-dir", native.resolve("build/native").absolutePath, "--output-on-failure")
}
tasks.named("check") { dependsOn(nativeTest) }

// ── JVM bindings: native library + FFM wiring for the JVM tests ──

val libkodecFileName = when {
    System.getProperty("os.name").startsWith("Mac", ignoreCase = true) -> "libkodec.dylib"
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) -> "libkodec.so"
    else -> "kodec.dll"
}
val libkodecFile = native.resolve("build/native").resolve(libkodecFileName)

// The frozen decode corpus for the JVM replay (decode.tsv + pixels/), extracted fresh from
// test-data before every jvmTest run — the corpus test must never replay a stale TSV.
val corpusDir = layout.buildDirectory.dir("corpus")
val corpusTsv = tasks.register<Exec>("corpusTsv") {
    group = "verification"
    description = "Extracts the decode corpus (decode.tsv + pixels/) from test-data."
    commandLine(
        "python3",
        native.resolve("tools/extract_corpus.py").absolutePath,
        "--test-data", rootProject.projectDir.resolve("test-data").absolutePath,
        "--out", corpusDir.get().asFile.absolutePath,
    )
    inputs.file(native.resolve("tools/extract_corpus.py"))
    inputs.dir(rootProject.projectDir.resolve("test-data"))
    outputs.dir(corpusDir)
}

tasks.named<Test>("jvmTest") {
    dependsOn(buildNative, corpusTsv)
    // The generated FFM bindings are restricted native access: the test JVM must allow them.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // KodecLibrary resolves the library through this override (the embedded-resource
    // path is the publishing task's — plan 5). Tests skip when the file is absent.
    environment("KODEC_NATIVE_LIB", libkodecFile.absolutePath)
    systemProperty("kodec.test.data", rootProject.projectDir.resolve("test-data").absolutePath)
    systemProperty("kodec.corpus.dir", corpusDir.get().asFile.absolutePath)
    // On the deep CI track prepareNative fetches the dependency sources first; build the
    // library from them, not before.
    mustRunAfter(tasks.named("prepareNative"))
}
