plugins {
  id("java-library")
  id("maven-publish")
}

group = "sozo.luascript"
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

tasks.withType<Test>().configureEach {
  testLogging {
    events("passed", "skipped", "failed")
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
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
        name.set("luascript")
        description.set("Game-agnostic Lua 5.3 scripting frontend, CFG emitter, and 65C816 mini-CPU toolkit.")
        url.set("https://github.com/sylph-dev/sozo")
      }
    }
  }
}
