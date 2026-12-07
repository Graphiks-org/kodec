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
    // where `:kodec:jvmTest` serves the session tests through the committed §6.10
    // embedded binaries (the loader's default path) instead of failing; CI wiring
    // for the fetch belongs to the publishing task (plan 5).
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

// ---------------------------------------------------------------------------
// Licence carriage for the published artifact (design §6.10, the kffi-harfbuzz
// pattern): kodec's Kotlin code is MIT; the four bundled libraries' licences
// accompany the artifact — as POM <licenses> entries every resolver sees, as
// classified licence files on the publication, and as META-INF/NOTICE.md inside
// the jar. The vendored recipe-provenance licences stay in
// kodec-native/LICENSES/ (unshipped): the shipped binaries' own licences are the
// eight files below. Never a predecessor-trace name in the POM or the notices.
// ---------------------------------------------------------------------------
val kodecLicensesDir = rootProject.layout.projectDirectory.dir("kodec-native/LICENSES")

// §6.10: ONE artifact at org.graphiks.kodec:kodec — the JVM-only v0.1 renames the
// jvm publication to the unsuffixed coordinate and drops the empty multiplatform
// root from the publish tasks.
publishing {
    publications.named<MavenPublication>("jvm") {
        artifactId = "kodec"
    }
}

// §6.10's "ONE artifact" rests on this guard: without it the empty
// multiplatform root publishes a POM-only build at the same GAV and Maven
// resolution would prefer it over the jar (M4). A removal must be a deliberate,
// verified act — `verifySingleMavenArtifact` re-pins it at build time.
tasks.withType<org.gradle.api.publish.maven.tasks.AbstractPublishToMaven>().configureEach {
    onlyIf { publication?.name != "kotlinMultiplatform" }
}

val verifySingleMavenArtifact = tasks.register("verifySingleMavenArtifact") {
    doLast {
        val publications = publishing.publications.withType<MavenPublication>().toList()
        // The ruled single-artifact surface: BOTH known publications carry the one
        // unsuffixed coordinate `kodec` (the jvm publication ships it; the multiplatform
        // root stays excluded from publish by the onlyIf guard below). Any suffixed or
        // third coordinate is a design change.
        val artifactIds = publications.map { it.artifactId }.sorted()
        check(artifactIds == listOf("kodec", "kodec")) {
            "the publication set drifted from §6.10's one-artifact contract: $artifactIds " +
                "(exactly one coordinate 'kodec' — the jvm publication ships it; the " +
                "multiplatform root stays excluded by the onlyIf guard below)"
        }
    }
}
tasks.named("check") { dependsOn(verifySingleMavenArtifact) }

publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            licenses {
                license {
                    name.set("The zlib license")
                    url.set("https://github.com/Graphiks-org/kodec/blob/master/kodec-native/LICENSES/zlib-LICENSE.txt")
                }
                license {
                    name.set("The libpng license (PNG Reference Library license version 2)")
                    url.set("https://github.com/Graphiks-org/kodec/blob/master/kodec-native/LICENSES/libpng-LICENSE.txt")
                }
                license {
                    name.set("The libjpeg-turbo license (IJG and BSD 3-clause)")
                    url.set("https://github.com/Graphiks-org/kodec/blob/master/kodec-native/LICENSES/libjpeg-turbo-LICENSE.md")
                }
                license {
                    name.set("The libwebp license (BSD 3-clause)")
                    url.set("https://github.com/Graphiks-org/kodec/blob/master/kodec-native/LICENSES/libwebp-COPYING.txt")
                }
            }
        }
        artifact(kodecLicensesDir.file("NOTICE.md").asFile) {
            classifier = "NOTICE"
            extension = "md"
        }
        artifact(kodecLicensesDir.file("zlib-LICENSE.txt").asFile) {
            classifier = "ZLIB"
            extension = "txt"
        }
        artifact(kodecLicensesDir.file("Chromium-BSD.txt").asFile) {
            classifier = "ZLIB-CHROMIUM-BSD"
            extension = "txt"
        }
        artifact(kodecLicensesDir.file("libpng-LICENSE.txt").asFile) {
            classifier = "LIBPNG"
            extension = "txt"
        }
        artifact(kodecLicensesDir.file("libjpeg-turbo-LICENSE.md").asFile) {
            classifier = "LIBJPEG-TURBO"
            extension = "md"
        }
        artifact(kodecLicensesDir.file("libjpeg-turbo-README.ijg").asFile) {
            classifier = "LIBJPEG-TURBO-IJG"
            extension = "txt"
        }
        artifact(kodecLicensesDir.file("libjpeg-turbo-SIMD.txt").asFile) {
            classifier = "LIBJPEG-TURBO-SIMD"
            extension = "txt"
        }
        artifact(kodecLicensesDir.file("libwebp-COPYING.txt").asFile) {
            classifier = "LIBWEBP"
            extension = "txt"
        }
        artifact(kodecLicensesDir.file("libwebp-PATENTS.txt").asFile) {
            classifier = "LIBWEBP-PATENTS"
            extension = "txt"
        }
    }
}

// M1 (the kffi parity): the licence TEXTS ride inside the jar, generated from
// kodec-native/LICENSES/ (never a third hand-copy). Classified artifacts remain
// for resolvers that fetch them separately.
tasks.named<Copy>("jvmProcessResources") {
    from(kodecLicensesDir) {
        into("META-INF/licenses")
        include("zlib-LICENSE.txt", "Chromium-BSD.txt", "libpng-LICENSE.txt")
        include("libjpeg-turbo-LICENSE.md", "libjpeg-turbo-README.ijg", "libjpeg-turbo-SIMD.txt")
        include("libwebp-COPYING.txt", "libwebp-PATENTS.txt")
    }
}

tasks.named<Test>("jvmTest") {
    dependsOn(buildNative, corpusTsv, tasks.named("jvmFaultTest"))
    // The generated FFM bindings are restricted native access: the test JVM must allow them.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // KodecLibrary resolves the library through this override — resolved at
    // EXECUTION time (doFirst): on the deep track buildNative has run by then, so
    // the suite tests the freshly built library; on a fresh checkout (no build)
    // the committed §6.10 binaries serve every test through the embedded path.
    // A configuration-time check here silently switched the merge gate's main JVM
    // suite to the committed binary (the final-review B1).
    doFirst {
        if (libkodecFile.exists()) {
            environment("KODEC_NATIVE_LIB", libkodecFile.absolutePath)
            logger.lifecycle("kodec jvmTest: KODEC_NATIVE_LIB = ${libkodecFile.absolutePath} (the fresh build under test)")
        } else {
            logger.lifecycle("kodec jvmTest: no built library — the committed §6.10 embedded binaries serve the suite")
        }
    }
    systemProperty("kodec.test.data", rootProject.projectDir.resolve("test-data").absolutePath)
    systemProperty("kodec.corpus.dir", corpusDir.get().asFile.absolutePath)
    // The POM-shape test reads the generated publication POM (wired below the
    // publishing block; the task fails closed when the publication is absent).
    dependsOn("generatePomFileForJvmPublication")
    systemProperty(
        "kodec.pom.file",
        layout.buildDirectory.file("publications/jvm/pom-default.xml").get().asFile.absolutePath,
    )
    // The fault matrix runs in its own JVM against the libkodec_fault variant (see
    // jvmFaultTest): the two session libraries must never coexist in one process.
    exclude("**/KodecFaultMatrixTest*")
    // On the deep CI track prepareNative fetches the dependency sources first; build the
    // library from them, not before.
    mustRunAfter(tasks.named("prepareNative"))
}

// The allocation-fault matrix through the binding: a separate Test JVM whose
// KODEC_NATIVE_LIB points at the TEST-ONLY libkodec_fault variant, so
// KodecLibrary/KodecSession run genuinely faulted sessions while the main
// library stays independent. Chained into jvmTest above — `./gradlew
// :kodec:jvmTest` runs the whole JVM suite, matrix included.
tasks.register<Test>("jvmFaultTest") {
    group = "verification"
    description = "Allocation-fault matrix through the binding (libkodec_fault variant)."
    val jvmTestTask = tasks.named<Test>("jvmTest")
    testClassesDirs = jvmTestTask.get().testClassesDirs
    classpath = jvmTestTask.get().classpath
    dependsOn(buildNative, corpusTsv, tasks.named("compileTestKotlinJvm"))
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val faultLibFileName = when {
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> "kodec_fault.dll"
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true) -> "libkodec_fault.so"
        else -> "libkodec_fault.dylib"
    }
    environment("KODEC_NATIVE_LIB", native.resolve("build/native").resolve(faultLibFileName).absolutePath)
    systemProperty("kodec.test.data", rootProject.projectDir.resolve("test-data").absolutePath)
    systemProperty("kodec.corpus.dir", corpusDir.get().asFile.absolutePath)
    // The public fault probes (R7) exercise the same variant through the public
    // adapter: the error-surfacing half of the matrix.
    include("**/KodecFaultMatrixTest*", "**/PublicFaultProbesTest*")
    mustRunAfter(tasks.named("prepareNative"))
}
