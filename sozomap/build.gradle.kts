plugins {
  id("java-library")
  id("application")
  id("maven-publish")
}

group = "sozo.sozomap"
version = "0.2.0-SNAPSHOT"

java {
  toolchain {
    languageVersion.set(JavaLanguageVersion.of(17))
  }
}

application {
  applicationName = "sozomap"
  mainClass.set("sozo.sozomap.cli.SozoMapCli")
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

dependencies {
  api("sozo.plugin:sozo-plugin-api:0.2.0-SNAPSHOT")
  api("sozo.kintsugi:kintsugi:0.2.0-SNAPSHOT")
  testImplementation("junit:junit:4.13.2")
}

publishing {
  publications {
    create<MavenPublication>("mavenJava") {
      from(components["java"])
      pom {
        name.set("sozomap")
        description.set("Canonical Tiled map IR, sparse map patch toolchain, renderer, and reachability validator.")
        url.set("https://github.com/sylph-dev/sozo")
      }
    }
  }
}

tasks.withType<Test>().configureEach {
  testLogging {
    events("passed", "skipped", "failed")
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
}
