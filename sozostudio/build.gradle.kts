plugins {
  id("java-library")
  id("application")
  id("maven-publish")
}

group = "sozo.sozostudio"
version = "0.2.0-SNAPSHOT"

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
  api("sozo.plugin:sozo-plugin-api:0.2.0-SNAPSHOT")
  api("sozo.kintsugi:kintsugi:0.2.0-SNAPSHOT")
  testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test>().configureEach {
  testLogging {
    events("passed", "skipped", "failed")
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
}

val jsSourceFiles = fileTree("src/main/resources/sozo/sozostudio/web/ide") {
  include("*.js")
}
val jsTestFiles = fileTree("src/test/js") {
  include("*.test.mjs")
}

val jsSyntaxCheck = tasks.register<Exec>("jsSyntaxCheck") {
  description = "Checks ES module syntax of Sozo Studio IDE scripts with node --check."
  group = "verification"
  inputs.files(jsSourceFiles)
  val files = jsSourceFiles.files.sortedBy { it.name }.map { it.relativeTo(projectDir).path }
  workingDir = projectDir
  commandLine(
    listOf("bash", "-euo", "pipefail", "-c", "for f in \"\$@\"; do node --check \"\$f\"; done", "--") + files
  )
}

val jsTest = tasks.register<Exec>("jsTest") {
  description = "Runs Sozo Studio IDE unit tests with node --test."
  group = "verification"
  dependsOn(jsSyntaxCheck)
  inputs.files(jsSourceFiles, jsTestFiles)
  val files = jsTestFiles.files.sortedBy { it.name }.map { it.relativeTo(projectDir).path }
  workingDir = projectDir
  commandLine(listOf("node", "--test") + files)
}

tasks.named("check") {
  dependsOn(jsTest)
}

publishing {
  publications {
    create<MavenPublication>("mavenJava") {
      from(components["java"])
      pom {
        name.set("sozostudio")
        description.set("Game-agnostic local Web Studio SDK and embedded HTTP host for Sozo.")
        url.set("https://github.com/sylph-dev/sozo")
      }
    }
  }
}
