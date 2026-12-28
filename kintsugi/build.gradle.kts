plugins {
  id("java-library")
  id("application")
  id("maven-publish")
}

group = "sozo.kintsugi"
version = "0.2.0-SNAPSHOT"

java {
  toolchain {
    languageVersion.set(JavaLanguageVersion.of(17))
  }
}

application {
  applicationName = "kintsugi"
  mainClass.set("sozo.kintsugi.cli.KintsugiCli")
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

tasks.named<Jar>("jar") {
  manifest {
    attributes(
      "Main-Class" to application.mainClass.get(),
      "Implementation-Title" to project.name,
      "Implementation-Version" to project.version.toString(),
    )
  }
}

tasks.withType<Test>().configureEach {
  testLogging {
    events("passed", "skipped", "failed")
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
}

dependencies {
  api("sozo.plugin:sozo-plugin-api:0.2.0-SNAPSHOT")
  testImplementation("junit:junit:4.13.2")
}

publishing {
  publications {
    create<MavenPublication>("mavenJava") {
      from(components["java"])
      pom {
        name.set("kintsugi")
        description.set("Deterministic SNES ROM lifter, linker, patch/codec library, and mod packager.")
        url.set("https://github.com/sylph-dev/sozo")
      }
    }
  }
}
