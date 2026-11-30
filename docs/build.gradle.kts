import org.gradle.api.tasks.Sync

plugins {
    // Version resolved by the buildSrc classpath (see buildSrc/build.gradle.kts).
    id("dev.opensavvy.dokka-mkdocs")
}

val copyKodecDokkaIntoMkDocs by tasks.registering(Sync::class) {
    dependsOn(project(":kodec").tasks.named("dokkaGenerateModuleMkdocs"))
    dependsOn(tasks.named("dokkaCopyIntoMkDocs"))

    from(project(":kodec").layout.buildDirectory.dir("dokka-module/mkdocs/module"))
    into(layout.projectDirectory.dir("docs/api/kodec"))
}

tasks.named("generateMkDocsNavigation") {
    dependsOn(copyKodecDokkaIntoMkDocs)
}
