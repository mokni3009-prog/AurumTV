pluginManagement {
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "com.google.devtools.ksp") {
                // Resolve the implementation module directly from
                // Maven Central; the plugin marker resolution failed
                // in CI 46900472647 although 2.3.14 is published.
                useModule(
                    "com.google.devtools.ksp:symbol-processing-gradle-plugin:" +
                        requested.version,
                )
            }
        }
    }
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "AurumTv"
include(":app")
