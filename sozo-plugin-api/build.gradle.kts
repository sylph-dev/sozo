plugins {
  id("java-library")
}

group = "sozo.plugin"
version = "0.1.0-SNAPSHOT"

java {
  toolchain {
    languageVersion.set(JavaLanguageVersion.of(17))
  }
}

tasks.withType<JavaCompile>().configureEach {
  options.encoding = "UTF-8"
  options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

val romsDirProp = providers.gradleProperty("sozo.romsDir").orNull
tasks.withType<Test>().configureEach {
  testLogging {
    events("passed", "skipped", "failed")
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
  if (!romsDirProp.isNullOrBlank()) {
    systemProperty("sozo.romsDir", romsDirProp)
  }
}

dependencies {
  testImplementation("junit:junit:4.13.2")
}
