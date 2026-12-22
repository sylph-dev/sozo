plugins {
  id("java-library")
  id("application")
}

group = "sozo.sozosprite"
version = "0.1.0-SNAPSHOT"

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
