pluginManagement {
  repositories {
    mavenCentral()
    gradlePluginPortal()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
  repositories {
    mavenCentral()
  }
}

rootProject.name = "sozostudio"

includeBuild("../sozo-plugin-api")
includeBuild("../kintsugi")
