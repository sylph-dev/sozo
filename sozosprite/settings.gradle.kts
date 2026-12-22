dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    mavenCentral()
  }
}

rootProject.name = "sozosprite"
includeBuild("../sozo-plugin-api")
includeBuild("../kintsugi")
