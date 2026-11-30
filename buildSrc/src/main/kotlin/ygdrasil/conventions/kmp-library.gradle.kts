@file:OptIn(ExperimentalAbiValidation::class)

package ygdrasil.conventions

import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
    id("org.jetbrains.kotlin.multiplatform")
}

kotlin {
    jvmToolchain(25)

    jvm()

    explicitApi()

    abiValidation()
}

// KGP ABI validation does not wire updateKotlinAbi/checkKotlinAbi ordering; Gradle 9+ fails
// with an implicit-dependency validation error when both are requested in one invocation
// (e.g. `:kodec:updateKotlinAbi :kodec:checkKotlinAbi`). Ordering them is Gradle's own suggested fix.
tasks.matching { it.name == "checkKotlinAbi" }.configureEach {
    mustRunAfter(tasks.matching { it.name == "updateKotlinAbi" })
}
