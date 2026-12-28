plugins {
  id("java-library")
  id("application")
  id("maven-publish")
}

group = "sozo.sozosprite"
version = "0.2.0-SNAPSHOT"

java {
  toolchain {
    languageVersion.set(JavaLanguageVersion.of(17))
  }
}

application {
  applicationName = "sozosprite"
  mainClass.set("sozo.sozosprite.cli.SozoSpriteCli")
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
        name.set("sozosprite")
        description.set("Canonical SNES OAM metasprite IR, atlas packer, and sparse sprite patch toolchain.")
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

val checkNoForbiddenImports = tasks.register("checkNoForbiddenImports") {
  doLast {
    val forbidden = listOf(
      "import java.awt.",
      "import javax.imageio.",
      "import javax.swing.",
      "import android.",
      "import java.util.HexFormat",
      "import java.util.zip.CRC32C"
    )
    val mainDir = file("src/main/java")
    if (mainDir.exists()) {
      mainDir.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { f ->
        val txt = f.readText()
        for (bad in forbidden) {
          if (txt.contains(bad)) {
            throw GradleException("Forbidden import '$bad' in ${f.relativeTo(projectDir)}")
          }
        }
      }
    }
  }
}

tasks.named("check") {
  dependsOn(checkNoForbiddenImports)
}
