import java.nio.file.Files
import java.nio.file.Paths

plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

/** Версия приложения для Mac (номер сборки растёт с каждой выпущенной версией — для синхронизации настроек). */
val appVersion = "0.9.20"
val appBuild = 21

kotlin { jvmToolchain(17) }

sourceSets {
    main {
        // анализ, зоны, плач, поворот камеры, синхронизация — общий код с приложением для ТВ и телефона
        kotlin.srcDir("../app/src/main/java/app/babymon/tv/core")
        resources.srcDir(layout.buildDirectory.dir("generated/res"))
    }
    test { kotlin.srcDir("../app/src/test/java/app/babymon/tv/core") }
}

val bytedeco = "1.5.14"
val natives = "macosx-arm64"
dependencies {
    // видео и звук с камеры (RTSP): FFmpeg — только под Mac на Apple Silicon
    implementation("org.bytedeco:javacv:$bytedeco") { isTransitive = false }
    implementation("org.bytedeco:javacpp:$bytedeco")
    implementation("org.bytedeco:javacpp:$bytedeco:$natives")
    implementation("org.bytedeco:ffmpeg:8.1.2-$bytedeco")
    implementation("org.bytedeco:ffmpeg:8.1.2-$bytedeco:$natives")
    implementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    implementation("org.json:json:20261213")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

// нейросеть и номер версии — в ресурсы приложения
val genRes = tasks.register("genRes") {
    val out = layout.buildDirectory.dir("generated/res")
    inputs.property("v", "$appVersion/$appBuild")
    inputs.file("../app/src/main/assets/yolo26n-416.onnx")
    inputs.file("../app/src/main/assets/xfeat-320.onnx")
    inputs.file("../app/src/main/assets/xfeat-match.onnx")
    outputs.dir(out)
    doLast {
        val d = out.get().asFile; d.mkdirs()
        file("../app/src/main/assets/yolo26n-416.onnx").copyTo(d.resolve("yolo26n-416.onnx"), overwrite = true)
        for (m in listOf("xfeat-320.onnx", "xfeat-match.onnx")) file("../app/src/main/assets/$m").copyTo(d.resolve(m), overwrite = true)
        d.resolve("version.properties").writeText("version=$appVersion\nbuild=$appBuild\n")
    }
}
tasks.named("processResources") { dependsOn(genRes) }

application {
    mainClass.set("app.babymon.desktop.MainKt")
    applicationDefaultJvmArgs = listOf("-Xmx512m", "-Dapple.awt.application.appearance=system", "-Dfile.encoding=UTF-8", "-Duser.language=ru", "-Duser.country=RU")
}

tasks.test {
    environment("BABYMON_FRAMES", System.getenv("BABYMON_FRAMES") ?: "")
    environment("BABYMON_PTZ", System.getenv("BABYMON_PTZ") ?: "")
}

// ---- сборка .app и .dmg (jpackage из JDK 17) ----
fun sh(vararg cmd: String) {
    val p = ProcessBuilder(*cmd).inheritIO().start()
    check(p.waitFor() == 0) { "${cmd.first()}: код ${p.exitValue()}" }
}
// ONNX Runtime везёт библиотеки под все системы (55 МБ) — оставляем только macOS на Apple Silicon
val onnxSlim = tasks.register<Zip>("onnxSlim") {
    val jar = configurations.runtimeClasspath.map { c -> c.files.first { it.name.startsWith("onnxruntime-") } }
    from(jar.map { zipTree(it) }) { exclude("ai/onnxruntime/native/linux-*/**", "ai/onnxruntime/native/win-*/**", "ai/onnxruntime/native/osx-x64/**") }
    archiveFileName.set("onnxruntime-osx-aarch64.jar")
    destinationDirectory.set(layout.buildDirectory.dir("slim"))
}
val stage = tasks.register<Sync>("stage") {
    from(tasks.named("jar"))
    from(configurations.runtimeClasspath) { exclude("onnxruntime-*.jar") }
    from(onnxSlim)
    into(layout.buildDirectory.dir("jpackage/input"))
}
val plist = tasks.register("plist") {
    val out = layout.buildDirectory.dir("jpackage/res")
    inputs.property("v", "$appVersion/$appBuild")
    inputs.file("packaging/Babymon.icns")
    outputs.dir(out)
    doLast {
        val d = out.get().asFile; d.mkdirs()
        file("packaging/Babymon.icns").copyTo(d.resolve("Babymon.icns"), overwrite = true)
        d.resolve("Info.plist").writeText("""<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "https://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleDevelopmentRegion</key><string>ru</string>
  <key>CFBundleAllowMixedLocalizations</key><true/>
  <key>CFBundleExecutable</key><string>Babymon</string>
  <key>CFBundleIconFile</key><string>Babymon.icns</string>
  <key>CFBundleIdentifier</key><string>app.babymon.desktop</string>
  <key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
  <key>CFBundleName</key><string>Видеоняня</string>
  <key>CFBundleDisplayName</key><string>Видеоняня</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>$appVersion</string>
  <key>CFBundleVersion</key><string>$appBuild</string>
  <key>LSMinimumSystemVersion</key><string>12.0</string>
  <key>LSApplicationCategoryType</key><string>public.app-category.utilities</string>
  <key>NSHighResolutionCapable</key><true/>
  <key>NSLocalNetworkUsageDescription</key><string>Видеоняня подключается к камере и к другим вашим видеоняням (ТВ, телефоны) в домашней сети.</string>
  <key>NSHumanReadableCopyright</key><string>Видеоняня</string>
</dict>
</plist>
""")
    }
}
val packageApp = tasks.register<Exec>("packageApp") {
    dependsOn(stage, plist)
    val outDir = layout.buildDirectory.dir("jpackage/out").get().asFile
    doFirst { outDir.deleteRecursively(); outDir.mkdirs() }
    commandLine(
        "${System.getProperty("java.home")}/bin/jpackage",
        "--type", "app-image",
        "--name", "Babymon",
        "--app-version", "1.0",          // для проверки jpackage; настоящая версия — в Info.plist
        "--mac-package-identifier", "app.babymon.desktop",
        "--input", layout.buildDirectory.dir("jpackage/input").get().asFile.path,
        "--main-jar", "desktop.jar",
        "--main-class", "app.babymon.desktop.MainKt",
        "--icon", file("packaging/Babymon.icns").path,
        "--resource-dir", layout.buildDirectory.dir("jpackage/res").get().asFile.path,
        "--java-options", "-Xmx512m -Dapple.awt.application.appearance=system -Dfile.encoding=UTF-8 -Duser.language=ru -Duser.country=RU",
        "--add-modules", "java.base,java.desktop,java.logging,java.naming,java.net.http,java.prefs,jdk.crypto.ec,jdk.unsupported,java.management,jdk.httpserver,jdk.zipfs",
        "--dest", outDir.path,
    )
    doLast {
        // в Finder — «Видеоняня.app»; подпись ad-hoc (без неё Mac на Apple Silicon не запустит программу)
        val app = outDir.resolve("Babymon.app")
        val named = outDir.resolve("Видеоняня.app")
        app.renameTo(named)
        // помощник уведомлений: macOS показывает их от имени «Видеоняни», нажатие открывает приложение
        val helper = named.resolve("Contents/Helpers/Notify.app/Contents")
        helper.resolve("MacOS").mkdirs(); helper.resolve("Resources").mkdirs()
        sh("swiftc", "-O", "-target", "arm64-apple-macos12", "-o", helper.resolve("MacOS/notify").path, file("packaging/notifier/main.swift").path)
        file("packaging/Babymon.icns").copyTo(helper.resolve("Resources/Babymon.icns"), overwrite = true)
        helper.resolve("Info.plist").writeText("""<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "https://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key><string>Видеоняня</string>
  <key>CFBundleDisplayName</key><string>Видеоняня</string>
  <key>CFBundleIdentifier</key><string>app.babymon.desktop.notify</string>
  <key>CFBundleExecutable</key><string>notify</string>
  <key>CFBundleIconFile</key><string>Babymon.icns</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>$appVersion</string>
  <key>CFBundleVersion</key><string>$appBuild</string>
  <key>LSMinimumSystemVersion</key><string>12.0</string>
  <key>LSUIElement</key><true/>
</dict>
</plist>
""")
        sh("codesign", "--force", "--sign", "-", named.resolve("Contents/Helpers/Notify.app").path)
        sh("codesign", "--force", "--deep", "--sign", "-", named.path)
    }
}
/** dist/videonyanya-mac.dmg: окно с приложением и ярлыком «Программы» — перетащить для установки. */
val dmg = tasks.register<Exec>("dmg") {
    dependsOn(packageApp)
    val src = layout.buildDirectory.dir("jpackage/dmg").get().asFile
    val target = rootProject.file("dist/videonyanya-mac.dmg")
    doFirst {
        // НЕ deleteRecursively(): он проходит по ссылке «Программы» внутрь /Applications и стирает приложения. rm -rf ссылки не открывает.
        sh("rm", "-rf", src.path); src.mkdirs()
        sh("ditto", layout.buildDirectory.dir("jpackage/out/Видеоняня.app").get().asFile.path, src.resolve("Видеоняня.app").path)
        Files.createSymbolicLink(src.resolve("Программы").toPath(), Paths.get("/Applications"))
        target.delete()
    }
    commandLine("hdiutil", "create", "-volname", "Видеоняня", "-srcfolder", src.path, "-ov", "-format", "UDZO", target.path)
}
