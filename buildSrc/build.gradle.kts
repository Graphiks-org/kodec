plugins {
    `kotlin-dsl`
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:${libs.versions.kotlin.get()}")
    implementation("org.jetbrains.dokka:dokka-gradle-plugin:${libs.plugins.kotlin.dokka.get().version}")
    implementation("com.vanniktech:gradle-maven-publish-plugin:${libs.versions.maven.publish.get()}")
    implementation("org.jetbrains.kotlinx:binary-compatibility-validator:${libs.versions.binary.compatibility.validator.get()}")
    implementation("dev.opensavvy.dokka.mkdocs:dokka-mkdocs:${libs.versions.dokka.mkdocs.get()}")
}
