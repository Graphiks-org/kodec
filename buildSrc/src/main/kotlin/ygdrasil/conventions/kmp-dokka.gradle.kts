package ygdrasil.conventions

import java.net.URI

plugins {
    id("org.jetbrains.dokka")
    id("dev.opensavvy.dokka-mkdocs")
}

dokka {
    moduleName.set("kodec")
    dokkaSourceSets.configureEach {
        sourceLink {
            localDirectory.set(project.file("src/commonMain/kotlin"))
            remoteUrl.set(URI("https://github.com/Graphiks-org/kodec/blob/master/kodec/src/commonMain/kotlin"))
            remoteLineSuffix.set("#L")
        }
    }
}
