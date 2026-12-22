plugins {
  id("java-library")
  id("application")
}

group = "sozo.sozostudio"
version = "0.1.0-SNAPSHOT"

java {
  toolchain {
    languageVersion.set(JavaLanguageVersion.of(17))
  }
}

application {
  applicationName = "sozostudio"
  mainClass.set("sozo.sozostudio.SozoStudioCli")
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
  api("sozo.plugin:sozo-plugin-api:0.1.0-SNAPSHOT")
  api("sozo.kintsugi:kintsugi:0.1.0-SNAPSHOT")
  testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test>().configureEach {
  testLogging {
    events("passed", "skipped", "failed")
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
}
