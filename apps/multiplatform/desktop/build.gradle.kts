import org.gradle.internal.extensions.stdlib.toDefaultLowerCase
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

plugins {
  kotlin("multiplatform")
  id("org.jetbrains.compose")
  id("org.jetbrains.kotlin.plugin.compose")
  id("io.github.tomtzook.gradle-cmake") version "1.2.2"
}

group = "chat.simplex"
version = extra["desktop.version_name"] as String


kotlin {
  jvm()
  sourceSets {
    val jvmMain by getting {
      dependencies {
        implementation(project(":common"))
        implementation(compose.desktop.currentOs)
      }
    }
    val jvmTest by getting
  }
}

// https://github.com/JetBrains/compose-multiplatform/tree/master/tutorials/Native_distributions_and_local_execution
compose {
  desktop {
    application {
      // For debugging via VisualVM
      val debugJava = false
      if (debugJava) {
        jvmArgs += listOf(
          "-Dcom.sun.management.jmxremote.port=8080",
          "-Dcom.sun.management.jmxremote.ssl=false",
          "-Dcom.sun.management.jmxremote.authenticate=false"
        )
      }
      mainClass = "chat.simplex.desktop.MainKt"
      val os = System.getProperty("os.name", "generic").toDefaultLowerCase()
      if (os.contains("mac")) {
        jvmArgs += "--add-exports=java.desktop/com.apple.eawt.event=ALL-UNNAMED"
      }
	    
		      if (os.contains("win")) {
        jvmArgs += listOf(
          "-Dskiko.gpu.priority=auto",
          "-Dskiko.directx.gpu.priority=auto",
          "-Dskiko.vsync.enabled=true"
        )
      }

      nativeDistributions {
        copyright = "(c) 2020-2026 SimpleX Chat"
        // For debugging via VisualVM
        if (debugJava) {
          modules("jdk.zipfs", "jdk.unsupported", "jdk.management.agent")
        } else {
          // 'jdk.unsupported' is for vlcj
          modules("jdk.zipfs", "jdk.unsupported")
        }
        // 'jdk.accessibility' provides Java Access Bridge on Windows - without it the app
        // fails to start with "Failed to launch JVM" when assistive technologies are enabled
        // in the system (see #4146). Packages are always built on the target OS, so only
        // the Windows build needs to bundle it.
        if (os.contains("win")) {
          // jdk.crypto.ec нужен для TLS/HTTPS (AI Chat, обновления) в урезанной JRE внутри MSI
          modules("jdk.accessibility", "java.management", "jdk.crypto.ec")
        }

        //includeAllModules = true
        outputBaseDir.set(project.file("../release"))
        appResourcesRootDir.set(project.file("../build/links"))
        targetFormats(
          TargetFormat.Deb, TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Exe
          //, TargetFormat.AppImage // Gradle doesn't sync on Mac with it
        )
        linux {
          iconFile.set(project.file("src/jvmMain/resources/distribute/simplex.png"))
          appCategory = "Messenger"
        }
        windows {
          packageName = "SimpleX-FLEX"
          iconFile.set(project.file("src/jvmMain/resources/distribute/simplex.ico"))
          console = false
          perUserInstall = false   // false = C:\Program Files\SimpleX-FLEX (с UAC); true = без прав админа
          dirChooser = true
          shortcut = true          // ярлык на рабочем столе
          menu = true              // ярлык в меню «Пуск»
          menuGroup = "SimpleX FLEX"
          upgradeUuid = "A7F3E210-9B4C-4D8E-8F1A-6C2D5E4B3A90"
        }


        macOS {
          packageName = "SimpleX"
          iconFile.set(project.file("src/jvmMain/resources/distribute/simplex.icns"))
          appCategory = "public.app-category.social-networking"
          bundleID = "chat.simplex.app"
          infoPlist {
            extraKeysRawXml = """
              <key>NSMicrophoneUsageDescription</key>
              <string>SimpleX needs microphone access to record voice messages</string>
              <key>CFBundleURLTypes</key>
              <array>
                <dict>
                  <key>CFBundleURLName</key>
                  <string>$bundleID</string>
                  <key>CFBundleURLSchemes</key>
                  <array>
                    <string>simplexchat</string>
                    <string>simplex</string>
                  </array>
                </dict>
              </array>
            """
          }
          val identity = rootProject.extra["desktop.mac.signing.identity"] as String?
          val keychain = rootProject.extra["desktop.mac.signing.keychain"] as String?
          val appleId = rootProject.extra["desktop.mac.notarization.apple_id"] as String?
          val password = rootProject.extra["desktop.mac.notarization.password"] as String?
          val teamId = rootProject.extra["desktop.mac.notarization.team_id"] as String?
          if (identity != null && keychain != null && appleId != null && password != null) {
            signing {
              sign.set(true)
              this.identity.set(identity)
              this.keychain.set(keychain)
            }
            notarization {
              this.appleID.set(appleId)
              this.password.set(password)
              this.teamID.set(teamId)
            }
          }
        }
               if (os.contains("mac") || os.contains("win")) {
          packageName = "SimpleX-FLEX"
        } else {
          packageName = "simplex-flex"
        }
        // Packaging requires to have version like MAJOR.MINOR.PATCH
                var adjustedVersion = rootProject.extra["desktop.version_name"] as String
        adjustedVersion = adjustedVersion.replace(Regex("[^0-9.]"), "")
        val split = adjustedVersion.split(".").filter { it.isNotBlank() }
        val major = (split.getOrNull(0)?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val minor = split.getOrNull(1)?.toIntOrNull() ?: 0
        val patch = split.getOrNull(2)?.toIntOrNull() ?: 0
        adjustedVersion = "$major.$minor.$patch"
        version = adjustedVersion
        packageVersion = adjustedVersion
      }
    }
  }
}

val cppPath = "../common/src/commonMain/cpp"
cmake {
  // Run this command to make build for all targets:
  // ./gradlew common:cmakeBuild -PcrossCompile
  if (project.hasProperty("crossCompile")) {
    machines.customMachines.register("linux-amd64") {
      toolchainFile.set(project.file("$cppPath/toolchains/x86_64-linux-gnu-gcc.cmake"))
    }
    /*machines.customMachines.register("linux-aarch64") {
      toolchainFile.set(project.file("$cppPath/toolchains/aarch64-linux-gnu-gcc.cmake"))
    }*/
    /*machines.customMachines.register("win-amd64") {
      toolchainFile.set(project.file("$cppPath/toolchains/x86_64-windows-mingw32-gcc.cmake"))
    }*/
    if (machines.host.name == "mac-amd64") {
      machines.customMachines.register("mac-amd64") {
        toolchainFile.set(project.file("$cppPath/toolchains/x86_64-mac-apple-darwin-gcc.cmake"))
      }
    }
    if (machines.host.name == "mac-aarch64") {
      machines.customMachines.register("mac-aarch64") {
        toolchainFile.set(project.file("$cppPath/toolchains/aarch64-mac-apple-darwin-gcc.cmake"))
      }
    }
  }
  val compileMachineTargets = arrayListOf<com.github.tomtzook.gcmake.targets.TargetMachine>(machines.host)
  compileMachineTargets.addAll(machines.customMachines)
  targets {
    val main by creating {
      cmakeLists.set(file("$cppPath/desktop/CMakeLists.txt"))
      targetMachines.addAll(compileMachineTargets.toSet())
      //if (machines.host.name.contains("win")) {
      //  cmakeArgs.add("-G MinGW Makefiles")
      //}
    }
  }
}

tasks.named("clean") {
  dependsOn("cmakeClean")
}
tasks.named("compileKotlinJvm") {
  dependsOn("cmakeBuildAndCopy")
}
tasks.withType<AbstractJPackageTask>().configureEach {
  if (targetFormat == TargetFormat.Msi) {
    doLast {
      val patchScript = project.file("../../../scripts/desktop/disable-msi-install-dir-wipe-windows.ps1")
      val msiFile = destinationDir.asFileTree
        .matching { include("*.msi") }
        .files
        .maxByOrNull { it.lastModified() }
      if (patchScript.exists() && msiFile != null) {
        exec {
          commandLine(
            "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
            "-File", patchScript.absolutePath,
            msiFile.absolutePath
          )
        }
      }
    }
  }
}
afterEvaluate {
  tasks.create("cmakeBuildAndCopy") {
    dependsOn("cmakeBuild")
    doLast {
      copy {
        from("${project(":desktop").buildDir}/cmake/main/linux-amd64")
        into("$cppPath/desktop/libs/linux-x86_64")
        include("*.so*")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
      copy {
        from("${project(":desktop").buildDir}/cmake/main/linux-aarch64")
        into("$cppPath/desktop/libs/linux-aarch64")
        include("*.so*")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
      copy {
        from("${project(":desktop").buildDir}/cmake/main/windows-amd64")
        into("$cppPath/desktop/libs/windows-x86_64")
        include("*.dll")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
	  copy {
        from("${project(":desktop").buildDir}/cmake/main/windows-amd64")
        into("../build/links/windows-x64")
        include("*.dll")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
      copy {
        from("${project(":desktop").buildDir}/cmake/main/mac-x86_64")
        into("$cppPath/desktop/libs/mac-x86_64")
        include("*.dylib")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
      copy {
        from("${project(":desktop").buildDir}/cmake/main/mac-aarch64")
        into("$cppPath/desktop/libs/mac-aarch64")
        include("*.dylib")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
    }
  }
}

tasks.register<JavaExec>("runP2pDemo") {
  group = "application"
  description = "Запуск консольного теста PQE P2P (host / direct / dht)"
  mainClass.set("chat.simplex.p2p.FlexP2pDemoKt")
  classpath = configurations.getByName("jvmRuntimeClasspath") + files(tasks.named("jvmJar"))
  standardInput = System.`in`
  val rawArgs = (project.findProperty("p2pArgs") as? String)?.trim().orEmpty()
  if (rawArgs.isNotEmpty()) {
    args(rawArgs.split(Regex("\\s+")))
  }
}

