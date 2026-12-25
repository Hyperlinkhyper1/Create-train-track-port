import org.jetbrains.kotlin.gradle.dsl.JvmTarget


plugins {
  kotlin("jvm") version "2.4.20"
  kotlin("plugin.serialization") version "2.4.20"
  java
  id("net.fabricmc.fabric-loom") version "1.17-SNAPSHOT"
  id("com.gradleup.shadow") version "9.6.1"
  id("com.modrinth.minotaur") version "2.+"
}

val mod_version: String by project
val minecraft_version: String by project
val maven_group: String by project
val archives_base_name: String by project
val create_version_short: String by project

version = mod_version
group = maven_group

val archives_version = "$mod_version+mc$minecraft_version-fabric"

repositories {
  mavenCentral()
  maven("https://api.modrinth.com/maven")  // Create Fly
}

val shadowDep: Configuration by configurations.creating
configurations.implementation.get().extendsFrom(shadowDep)

val fabric_loader_version: String by project
val fabric_api_version: String by project
val fabric_kotlin_version: String by project
val create_version: String by project
val ktor_version: String by project
val kotlin_json_version: String by project
val kotlin_css_version: String by project

dependencies {
  minecraft("com.mojang:minecraft:$minecraft_version")

  implementation("net.fabricmc:fabric-loader:$fabric_loader_version")
  implementation("net.fabricmc.fabric-api:fabric-api:$fabric_api_version")
  implementation("net.fabricmc:fabric-language-kotlin:$fabric_kotlin_version")

  // The official Create Fabric port never went past 1.20.1; Create Fly is the
  // maintained Fabric port for 1.21.1+ and ships the same `create` mod id.
  implementation("maven.modrinth:create-fly:$create_version")

  shadowDep("io.ktor:ktor-server-core-jvm:$ktor_version")
  shadowDep("io.ktor:ktor-server-cio-jvm:$ktor_version")
  shadowDep("io.ktor:ktor-server-cors-jvm:$ktor_version")
  shadowDep("org.jetbrains.kotlinx:kotlinx-serialization-json:$kotlin_json_version")
  shadowDep("org.jetbrains.kotlin-wrappers:kotlin-css:$kotlin_css_version")
}

val targetJavaVersion = 25

tasks {
  processResources {
    inputs.property("version", project.version)
    filteringCharset = "UTF-8"

    filesMatching("fabric.mod.json") {
      expand(
        "version" to version,
        "minecraft_version" to minecraft_version,
        "fabric_loader_version" to fabric_loader_version,
        "fabric_api_version" to fabric_api_version,
        "fabric_kotlin_version" to fabric_kotlin_version
      )
    }
  }

  compileKotlin {
    compilerOptions.jvmTarget.set(JvmTarget.fromTarget(targetJavaVersion.toString()))
  }

  withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(targetJavaVersion)
  }

  // Minecraft is shipped unobfuscated from 26.1 onwards, so Loom runs in its
  // no-remap mode: there is no remapJar step and shadowJar produces the mod jar.
  shadowJar {
    archiveBaseName.set(archives_base_name)
    archiveVersion.set(archives_version)
    archiveClassifier.set("")

    dependencies {
      exclude(dependency("org.jetbrains.kotlin:.*"))
      exclude(dependency("org.jetbrains.kotlinx:kotlinx-coroutines-.*"))
      exclude(dependency("org.slf4j:.*"))
    }
    configurations.set(listOf(shadowDep))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
  }

  // The plain jar lacks the bundled libraries (Ktor etc.) and crashes on world
  // load, so keep it out of build/libs: only the jar to publish belongs there.
  jar {
    archiveClassifier.set("slim")
    destinationDirectory.set(layout.buildDirectory.dir("devlibs"))
  }

  assemble {
    dependsOn(shadowJar)
  }
}

java {
  val javaVersion = JavaVersion.toVersion(targetJavaVersion)
  if (JavaVersion.current() < javaVersion) {
    toolchain.languageVersion.set(JavaLanguageVersion.of(targetJavaVersion))
  }
}

val modrinth_id: String by project

modrinth {
  token.set(System.getenv("MODRINTH_TOKEN"))
  projectId.set(modrinth_id)
  versionNumber.set("$mod_version")
  versionName.set("CTM Fabric $mod_version")
  gameVersions.add(minecraft_version)
  loaders.add("fabric")
  loaders.add("quilt")
  dependencies {
    required.project("create-fly")
    required.project("fabric-api")
    required.project("fabric-language-kotlin")
  }

  uploadFile.set { tasks.shadowJar.get().archiveFile }
  changelog.set(project.file("CHANGELOG.md").readText())
  syncBodyFrom.set(project.file("README.md").readText())
}

tasks.modrinth.get().dependsOn(tasks.modrinthSyncBody)
