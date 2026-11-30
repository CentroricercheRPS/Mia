pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

// Billionaire (TUI) is published on GitHub Packages, which requires a token even for reading.
// Credentials go in ~/.gradle/gradle.properties (NEVER in the repository):
//   gh_user=<GitHub user>
//   gh_token=<token with read:packages>
// Alternatively, with a local copy of the source:  -Pmia.billionaireDir=../billionaire
val billionaireDir = providers.gradleProperty("mia.billionaireDir").orNull
if (billionaireDir != null) {
    includeBuild(billionaireDir) {
        dependencySubstitution {
            substitute(module("dev.billionaire:billionaire")).using(project(":billionaire"))
        }
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://maven.pkg.github.com/CentroricercheRPS/Billionaire") {
            name = "billionaire"
            credentials {
                username = providers.gradleProperty("gh_user").orNull
                password = providers.gradleProperty("gh_token").orNull
            }
            content { includeGroup("dev.billionaire") }
        }
    }
}

rootProject.name = "mia"
