package ygdrasil.conventions

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlinx.binary-compatibility-validator")
}

kotlin {
    jvmToolchain(25)

    jvm()

    explicitApi()
}

// binary-compatibility-validator does not wire apiDump/apiCheck ordering; Gradle 9+ fails
// with an implicit-dependency validation error when both are requested in one invocation
// (e.g. `:kodec:apiDump :kodec:apiCheck`). Ordering them is the validator's own suggested fix.
tasks.matching { it.name.endsWith("ApiCheck") }.configureEach {
    mustRunAfter(tasks.matching { it.name.endsWith("ApiDump") })
}
