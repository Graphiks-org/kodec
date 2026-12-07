package ygdrasil.conventions

plugins {
    id("com.vanniktech.maven.publish")
}

group = "org.graphiks.kodec"
version = (project.findProperty("releaseVersion") as? String)
    ?.takeIf { it.isNotBlank() }
    ?: "0.1.0-SNAPSHOT"

val isPublishing = project.findProperty("signingInMemoryKey")?.toString()?.isNotBlank() == true
    || project.findProperty("signing.keyId")?.toString()?.isNotBlank() == true

mavenPublishing {
    if (isPublishing) {
        publishToMavenCentral()
        signAllPublications()
    }
    coordinates(group.toString(), "kodec", version.toString())

    pom {
        name.set("kodec")
        description.set("Image codecs for Kotlin Multiplatform: read, inspect and write PNG, JPEG, WebP, GIF, BMP, ICO and WBMP images")
        url.set("https://github.com/Graphiks-org/kodec")

        licenses {
            license {
                name.set("The MIT License")
                url.set("https://opensource.org/licenses/MIT")
            }
        }

        developers {
            developer {
                id.set("ygdrasil-io")
                name.set("Ygdrasil team")
                email.set("contact@ygdrasil.com")
            }
        }

        scm {
            connection.set("scm:git:https://github.com/Graphiks-org/kodec.git")
            developerConnection.set("scm:git:ssh://github.com/Graphiks-org/kodec.git")
            url.set("https://github.com/Graphiks-org/kodec")
        }
    }
}
