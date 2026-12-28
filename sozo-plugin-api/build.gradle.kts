plugins {
  id("java-library")
  id("maven-publish")
}

group = "sozo.plugin"
version = "0.2.0-SNAPSHOT"

java {
  toolchain {
    languageVersion.set(JavaLanguageVersion.of(17))
  }
}

tasks.withType<JavaCompile>().configureEach {
  options.encoding = "UTF-8"
  options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.named<JavaCompile>("compileJava") {
  options.release.set(17)
}

tasks.named<JavaCompile>("compileTestJava") {
  options.release.set(17)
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

publishing {
  publications {
    create<MavenPublication>("mavenJava") {
      from(components["java"])
      pom {
        name.set("sozo-plugin-api")
        description.set("Game-agnostic Java 17 plugin SPI and shared compiler core for Sozo.")
        url.set("https://github.com/sylph-dev/sozo")
      }
    }
  }
}
