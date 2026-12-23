import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import javax.imageio.ImageIO
import java.util.Properties
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    kotlin("jvm") version "2.2.20"
    id("org.jetbrains.compose") version "1.10.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.20"
    // @Serializable for the agent launcher's account config and session event log. The runtime
    // (kotlinx-serialization-json) was already a dependency; this adds only the compiler plugin
    // that generates serializers, so nothing new ships in the app image.
    kotlin("plugin.serialization") version "2.2.20"
}

// Explicit source verification for changes the operator intends to release later. Ordinary test
// runs still rebuild and install the desktop image; no task exclusions are needed for this mode.
val verificationOnly = providers.gradleProperty("verificationOnly").map { it.toBooleanStrict() }.orElse(false)

kotlin {
    jvmToolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

val cefRuntimeConfig = Properties().apply {
    file("native/cef/runtime.properties").inputStream().use { load(it) }
}
val browserOs = when {
    System.getProperty("os.name").startsWith("Windows") -> "windows"
    System.getProperty("os.name").startsWith("Mac") -> "macosx"
    else -> "linux"
}
val browserArch = when (System.getProperty("os.arch")) {
    "aarch64", "arm64" -> "arm64"
    "arm" -> "arm"
    "x86", "i386" -> "i386"
    else -> "amd64"
}
val cefNativeVersion = "jcef-${cefRuntimeConfig.getProperty("jcefCommit")}+cef-${cefRuntimeConfig.getProperty("version")}+g${cefRuntimeConfig.getProperty("cefCommit").take(7)}+chromium-${cefRuntimeConfig.getProperty("chromiumVersion")}"
val cefNativeUpstream = configurations.create("cefNativeUpstream") {
    isCanBeConsumed = false
    isTransitive = false
}
val correctedCefJar = layout.buildDirectory.file("cef-runtime/jcef-natives-fixed.jar")
val cefRuntimeResources = layout.buildDirectory.dir("generated/cef-runtime")
val testCefPackaging = tasks.register<Exec>("testCefPackaging") {
    group = "verification"
    description = "Check native runtime and update packaging helpers"
    onlyIf { browserOs == "linux" }
    commandLine("python3", "-B", "-m", "unittest", "discover", "-s", "src/test/python", "-p", "test_*.py")
}
val prepareCefRuntime = if (browserOs == "linux") tasks.register<Exec>("prepareCefRuntime") {
    group = "build setup"
    description = "Package the pinned Linux CEF runtime with malloc diagnostics disabled"
    inputs.files(cefNativeUpstream, fileTree("native/cef"), "scripts/build-cef-runtime.py")
    outputs.file(correctedCefJar)
    outputs.dir(cefRuntimeResources)
    doFirst {
        commandLine("python3", "scripts/build-cef-runtime.py",
            "--base-native", cefNativeUpstream.singleFile.absolutePath,
            "--output", correctedCefJar.get().asFile.absolutePath,
            "--metadata", cefRuntimeResources.get().file("nop-cef-runtime.properties").asFile.absolutePath,
            "--arch", browserArch)
    }
} else null

dependencies {
    implementation("org.jetbrains.jewel:jewel-int-ui-standalone:0.34.0-253.32098.37")
    implementation(compose.desktop.currentOs) {
        exclude(group = "org.jetbrains.compose.material")
    }

    implementation("net.java.dev.jna:jna:5.17.0")
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.1.1.202505221757-r")
    implementation("io.github.java-diff-utils:java-diff-utils:4.16")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.xerial:sqlite-jdbc:3.50.3.0")
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.24.0")

    // Real terminal for launcher runs: pty4j allocates a pseudo-terminal (so child processes see
    // a TTY and password prompts / full-screen apps work), JediTerm is the Swing VT100 widget that
    // renders it — the same stack IntelliJ's embedded terminal uses. jediterm-* resolve from the
    // intellij-dependencies repo declared in settings.gradle.kts; slf4j-nop silences jediterm-ui's
    // "no SLF4J provider" warning. pty4j reuses the JNA dependency already declared above.
    implementation("org.jetbrains.pty4j:pty4j:0.13.12")
    implementation("org.jetbrains.jediterm:jediterm-core:3.72")
    implementation("org.jetbrains.jediterm:jediterm-ui:3.72")
    implementation("org.slf4j:slf4j-nop:2.0.9")

    implementation("me.friwi:jcefmaven:${cefRuntimeConfig.getProperty("version")}")
    val nativeCoordinates = "me.friwi:jcef-natives-$browserOs-$browserArch:$cefNativeVersion"
    add(cefNativeUpstream.name, nativeCoordinates)
    // Linux ships the library with optional malloc diagnostics disabled.
    // It cannot silently fall back to the upstream native artifact during packaging.
    if (prepareCefRuntime != null) runtimeOnly(files(correctedCefJar).builtBy(prepareCefRuntime))
    else runtimeOnly(nativeCoordinates)

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.13.4")
}

tasks.test {
    dependsOn(testCefPackaging)
    useJUnitPlatform()
    systemProperty("nop.test.gradleHome", gradle.gradleHomeDir!!.absolutePath)
    maxHeapSize = "512m"
    // Software rendering allocates native memory outside the heap; return freed allocations regularly.
    jvmArgs("-XX:TrimNativeHeapInterval=60000")
    // RepoWatcherTest kills the JDK's own watch thread, which nothing public can do, to prove nop
    // survives what an OutOfMemoryError does to it.
    jvmArgs("--add-opens=java.base/sun.nio.fs=ALL-UNNAMED")
    // After tests pass, refresh the deployed jar that the desktop launcher points at. Skipping
    // this step has bitten us — code under test would change but the menu icon still ran the
    // stale jar from build/compose/binaries/main/app/nop/. Up-to-date checks make this a ~1s
    // no-op when nothing has changed.
    if (!verificationOnly.get()) finalizedBy("installDesktopEntry")
    // Accounts.dataRoot follows XDG_DATA_HOME. Without this, a test that opens an agent tab writes
    // its session log and project memory into the user's real ~/.local/share/nop/agent.
    environment("XDG_DATA_HOME", layout.buildDirectory.dir("test-data-home").get().asFile.absolutePath)
    // And its config, which is where nop.log is: tests that start sessions and updates log what they
    // make up, and read in the user's real log those lines pass for things that happened.
    environment("XDG_CONFIG_HOME", layout.buildDirectory.dir("test-config-home").get().asFile.absolutePath)
}

if (prepareCefRuntime != null) {
    sourceSets.main { resources.srcDir(cefRuntimeResources) }
    tasks.named("processResources") { dependsOn(prepareCefRuntime) }
}

// Native Chromium regression test with an invented virtual sidebar, no Slack sign-in.
// On headless Linux: xvfb-run -a ./gradlew testSlackSidebar
// Kept in a separate JVM because CEF owns a process-wide native singleton.
tasks.register<JavaExec>("testSlackSidebar") {
    group = "verification"
    description = "Check Slack channel expansion and virtual scrolling in embedded Chromium"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("iondrive.nop.browser.SlackSidebarSmoke")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    args(layout.buildDirectory.dir("slack-sidebar-smoke").get().asFile.absolutePath)
}

// This test forces CEF's native allocator sampler past the 2/4 GiB boundaries.
// Keep it in its own JVM so a native abort fails the check without killing Gradle.
tasks.register<JavaExec>("testCefMemory") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("iondrive.nop.browser.CefMemorySmoke")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    jvmArgs("-XX:-CreateCoredumpOnCrash")
    args(layout.buildDirectory.dir("cef-memory-test").get().asFile.absolutePath)
}

// Closing the browsers at a quit, and being replaced by an exec at a restart, both against real CEF.
// Each case gets its own JVM, so a native crash fails that case and not Gradle.
tasks.register<JavaExec>("testCefShutdown") {
    group = "verification"
    description = "Check that embedded Chromium survives nop quitting and restarting in place"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("iondrive.nop.browser.CefShutdownSmoke")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    args(layout.buildDirectory.dir("cef-shutdown-test").get().asFile.absolutePath)
}

// The version nop reports about itself, read at runtime by iondrive.nop.update.BuildInfo. Taken from
// packageVersion below (which scripts/release.sh bumps) so there is one place the version lives; the
// self-updater compares it with the latest release, and a build that cannot say what it is would be
// offered every release as an upgrade.
val buildInfoDir = layout.buildDirectory.dir("generated/buildinfo")
val generateBuildInfo = tasks.register("generateBuildInfo") {
    group = "build"
    description = "Write nop-build.properties with the version this build packages as"
    val version = provider { compose.desktop.application.nativeDistributions.packageVersion ?: "0.0.0" }
    // The handover this build adopts (Handover.VERSION), so a nop about to restart into a downloaded
    // update can tell, without running it, whether it would take over the running terminals.
    val handoverSource = layout.projectDirectory.file("src/main/kotlin/iondrive/nop/ipc/Handover.kt")
    val handover = provider {
        Regex("""const val VERSION = (\d+)""").find(handoverSource.asFile.readText())?.groupValues?.get(1)
            ?: throw GradleException("no `const val VERSION` in ${handoverSource.asFile}")
    }
    inputs.property("version", version)
    inputs.property("handover", handover)
    outputs.dir(buildInfoDir)
    doLast {
        val file = buildInfoDir.get().asFile.resolve("iondrive/nop/update/nop-build.properties")
        file.parentFile.mkdirs()
        file.writeText("version=${version.get()}\nhandover=${handover.get()}\n")
    }
}
sourceSets.main { resources.srcDir(generateBuildInfo) }

compose.desktop {
    application {
        mainClass = "iondrive.nop.MainKt"
        // WindowClass sets AWT's X11 window class from NOP_WM_CLASS, through a private field.
        // X11WindowMove takes the AWT lock (SunToolkit, in sun.awt) and uses XlibWrapper.
        jvmArgs += listOf(
            "--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED",
            "--add-opens=java.desktop/sun.awt=ALL-UNNAMED",
        )
        if (System.getProperty("os.name").startsWith("Mac")) {
            jvmArgs += listOf(
                "--add-opens=java.desktop/sun.lwawt=ALL-UNNAMED",
                "--add-opens=java.desktop/sun.lwawt.macosx=ALL-UNNAMED",
            )
        }
        javaHome = javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(21)
        }.get().metadata.installationPath.asFile.absolutePath

        // A desktop editor never needs the JVM default max heap (¼ of RAM — ~15 GB on a 62 GB
        // box), so the cap stays as a runaway guard. It was 512 MB, which is not enough: with a few
        // windows and dozens of projects open the live heap reaches ~200 MB, and one JGit status of
        // a large checkout (220k files) allocates ~470 MB of short-lived garbage. Squeezed into
        // what was left, that garbage outlived the young generation and was promoted, and nop spent
        // its days in back-to-back full collections (2,300 of them, 207 s, in one session). 2 GB
        // gives it room to die young. A concurrent periodic collection lets G1 shrink the committed
        // heap when the editor is quiet, even if it isn't allocating enough to trigger a collection,
        // but G1 only gives back what is above MaxHeapFreeRatio, 70% free by default: a heap that
        // grew to 1.4 GB for a burst stays there while 400 MB of it is in use. At 30% the quiet
        // heap shrinks to about 1.4x what is live, and grows again as soon as a burst needs it.
        // String dedup reclaims the many identical strings the index produces (repeated file
        // paths, symbol names); it requires G1, which is already the default GC.
        // The native heap needs trimming as well. glibc keeps what a thread frees inside that
        // thread's malloc arena rather than giving it back, and Skia frees a paragraph's native
        // memory only when the GC reaches its Java wrapper, so a burst of text layout leaves
        // gigabytes resident long after it was freed. Trimming once a minute returns it.
        jvmArgs += listOf(
            "-Xmx2g", "-XX:G1PeriodicGCInterval=60000",
            "-XX:MinHeapFreeRatio=10", "-XX:MaxHeapFreeRatio=30",
            "-XX:+UseStringDeduplication", "-XX:TrimNativeHeapInterval=60000",
        )

        nativeDistributions {
            targetFormats(TargetFormat.AppImage, TargetFormat.Deb, TargetFormat.Dmg, TargetFormat.Msi)
            // JGit's WindowCache publishes a JMX MBean on first use, so the jlinked runtime
            // must include java.management or opening any repo throws NoClassDefFoundError.
            // java.compiler + jdk.compiler carry the javac that iondrive.nop.lang.JavaParse parses
            // Java sources with; without them ToolProvider.getSystemJavaCompiler() returns null in
            // the packaged app and every Java feature silently switches itself off. Costs ~18 MB
            // in the jlinked image (88 MB -> 106 MB), which is the whole price of the Java support.
            // java.net.http carries the HttpClient the agent launcher reads account usage with;
            // without it the packaged app throws NoClassDefFoundError the first time it polls,
            // which the dev build never shows because a full JDK has the module anyway.
            // jdk.net is the same story for the peer-credential check on the socket the agents
            // message each other through (agent/AgentSocket.kt); without it every message is refused.
            // jdk.jfr makes Flight Recorder available in the packaged app. Without it
            // `jcmd <pid> JFR.start` answers "Module jdk.jfr not found. Flight Recorder can not be
            // enabled", which leaves no allocation profiler at all on a running nop — only
            // GC.class_histogram and jstat, i.e. what is on the heap rather than what is creating
            // it. That gap cost real time on 2026-10-02: a ~265 MiB/s allocation rate had to be
            // chased by reading histograms and guessing at call sites, and the first two guesses
            // were wrong. Costs ~2 MB in the jlinked image.
            // Analyzed projects can use every Java SE API, including modules nop itself never loads.
            // jdk.unsupported is sun.misc.Signal: how nop takes SIGTERM itself rather than be ended by
            // it without a trace — see EndSignals.
            // jdk.management exposes HotSpot's diagnostic command for the per-user GC log path.
            modules("java.se", "java.management", "java.compiler", "jdk.compiler", "java.net.http", "jdk.net", "jdk.jfr", "jdk.management", "jdk.unsupported")
            packageName = "nop"
            packageVersion = "2.1.6"
            description = "Desktop editor and change reviewer"
            vendor = "iondrive"
            copyright = "Copyright (c) 2026 iondrive. All rights reserved."

            linux {
                menuGroup = "Development"
                appCategory = "Development"
                shortcut = true
            }
            windows {
                menuGroup = "nop"
                shortcut = true
                // Stable UUID lets future MSIs upgrade this install in place instead of
                // appearing as a separate "nop" entry in Add/Remove Programs. Generated once
                // with `uuidgen` — never change it for an existing product line.
                upgradeUuid = "5a7e1f2b-9c4d-4a3e-8b1f-2d6c4b1a9e07"
            }
        }
    }
}

// Refuse a build that excludes the task which rebuilds the app image.
//
// The user runs build/compose/binaries/main/app/nop/, not src/. installDesktopEntry finalizes
// `test` and pulls in createDistributable, so it is what gets a change in front of them — and it
// runs even when a test fails, on purpose. `./gradlew test -x installDesktopEntry` therefore ends
// green while shipping nothing, which is not a hypothetical: c0d0ea8 ("moving contrast lookup off
// the draw path") passed its tests that way on 2026-10-02 and sat unbuilt for half an hour while
// the operator measured the old code still running and read it as the fix having failed.
//
// Agents are the ones who reach for -x, and only some of them read the repo's instructions, so the
// gate lives here where every build goes through it regardless of who or what started it.
// AGENTS.md explains the rule; this makes skipping it an error rather than a silent no-op.
val excludedImageTasks = gradle.startParameter.excludedTaskNames
    .filter { it.substringAfterLast(':') in setOf("installDesktopEntry", "createDistributable", "installLocalCopy") }
if (excludedImageTasks.isNotEmpty()) {
    throw GradleException(
        """
        Refusing to build with ${excludedImageTasks.joinToString(", ") { "-x $it" }}.

        That skips rebuilding build/compose/binaries/main/app/nop/, or copying it to
        ~/.local/opt/nop, which is what the user actually runs, so the build would pass while your
        change reached nobody. installDesktopEntry rebuilds the image even when a test fails, which
        is why it must not be excluded.

        Run ./gradlew test with no -x, then tell the user to restart nop. See AGENTS.md.
        """.trimIndent(),
    )
}

// Installs a .desktop entry into ~/.local/share/applications. A release installation keeps its
// launcher; otherwise the entry points at createDistributable's output.
// Inputs/outputs are declared so `./gradlew --continuous installDesktopEntry` re-runs on edits.
tasks.register("installDesktopEntry") {
    group = "distribution"
    description = "Write the desktop launcher while preserving release installations"
    dependsOn("createDistributable")
    finalizedBy("installLocalCopy")

    val distDir = layout.buildDirectory.dir("compose/binaries/main/app/nop")
    val home = System.getProperty("user.home")
    val installed = file("$home/.local/opt/nop")
    val launcher = providers.provider {
        if (installed.isDirectory && !installed.resolve(".built-from-checkout").isFile) installed.resolve("bin/nop")
        else distDir.get().asFile.resolve("bin/nop")
    }
    val desktopFile = file("$home/.local/share/applications/iondrive.nop.desktop")
    // Install at multiple sizes under the hicolor theme so GNOME / KDE / XFCE icon caches can
    // pick the right one. Most desktops look up Icon=iondrive.nop here first; an absolute path
    // in the .desktop entry works as a fallback for the launchers that don't follow the spec.
    val iconSizes = listOf(48, 64, 128, 256)
    val themedIcons = iconSizes.map { size ->
        size to file("$home/.local/share/icons/hicolor/${size}x${size}/apps/iondrive.nop.png")
    }
    val fallbackIcon = file("$home/.local/share/icons/iondrive.nop.png")
    // Only the main checkout gets to own the launcher. A linked git worktree (an agent's throwaway
    // checkout) builds a distributable that is deleted along with the worktree, and Exec= would be
    // left pointing at a path that no longer exists. A .desktop entry whose binary is missing is
    // rejected wholesale by GLib — so the dock loses nop's name and icon, not just the click,
    // falling back to a generic tile labelled "iondrive.nop". A linked worktree has .git as a file
    // (a gitdir: pointer) rather than a directory.
    val checkout = rootDir
    val isLinkedWorktree = checkout.resolve(".git").isFile

    inputs.dir(distDir)
    inputs.property("launcher", launcher.map { it.absolutePath })
    outputs.files(desktopFile, fallbackIcon, *themedIcons.map { it.second }.toTypedArray())

    doLast {
        if (isLinkedWorktree) {
            println("Skipping desktop entry: $checkout is a linked git worktree. Run installDesktopEntry from the main checkout so the launcher points at a distributable that outlives it.")
            return@doLast
        }

        // Draw the "n" tile at each requested size in a neutral grey, so the launcher icon
        // exists even before any project window picks its tint. Per-window icons override at
        // runtime via Window(icon = …). Java2D keeps this self-contained.
        fun renderTile(size: Int): BufferedImage {
            val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
            val g = img.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g.composite = AlphaComposite.Src
                g.color = Color(0, 0, 0, 0)
                g.fillRect(0, 0, size, size)
                g.color = Color(0x4F, 0x55, 0x66)
                val arc = size / 5
                g.fillRoundRect(0, 0, size, size, arc, arc)
                g.color = Color(0xF7, 0xF8, 0xFA)
                g.font = Font(Font.SANS_SERIF, Font.BOLD, (size * 0.72f).toInt())
                val fm = g.fontMetrics
                val txt = "n"
                val tx = (size - fm.stringWidth(txt)) / 2
                val ty = (size - fm.height) / 2 + fm.ascent - (size / 24)
                g.drawString(txt, tx, ty)
            } finally {
                g.dispose()
            }
            return img
        }

        for ((size, file) in themedIcons) {
            file.parentFile.mkdirs()
            ImageIO.write(renderTile(size), "PNG", file)
        }
        fallbackIcon.parentFile.mkdirs()
        ImageIO.write(renderTile(128), "PNG", fallbackIcon)

        desktopFile.parentFile.mkdirs()
        val bin = launcher.get()
        // Icon= uses the icon-theme name (iondrive.nop); launchers resolve it against the
        // hicolor PNGs above. StartupWMClass must match the actual WM_CLASS the running window
        // advertises — Compose Desktop / Skiko derive that from the JVM main class name and we
        // have no Java-side hook to override before the X11 toolkit caches it, so we mirror the
        // generated value here rather than try to rename it.
        desktopFile.writeText(
            """
            [Desktop Entry]
            Type=Application
            Name=nop
            GenericName=Desktop editor
            Comment=Desktop editor and change reviewer
            Exec=${bin.absolutePath} %F
            Icon=iondrive.nop
            Terminal=false
            Categories=Development;TextEditor;
            StartupWMClass=iondrive-nop-MainKt
            """.trimIndent() + "\n",
        )
        // Best-effort cache refresh so newly-installed icons + .desktop are visible without
        // having to log out. Both tools are widely available; failures are ignored.
        listOf(
            listOf("update-desktop-database", "$home/.local/share/applications"),
            listOf("gtk-update-icon-cache", "-f", "-t", "$home/.local/share/icons/hicolor"),
        ).forEach { cmd ->
            runCatching {
                ProcessBuilder(cmd).redirectErrorStream(true).start().waitFor()
            }
        }
        println("Wrote ${desktopFile.absolutePath} -> ${bin.absolutePath}")
        for ((_, f) in themedIcons) println("Wrote ${f.absolutePath}")
        println("Wrote ${fallbackIcon.absolutePath}")
    }
}

// Replaces the installed copy at ~/.local/opt/nop with this build's app image, when that copy is
// itself a build of a checkout.
//
// A workspace can run nop from there rather than from build/: its `nop` on PATH links to
// ~/.local/opt/nop/bin/nop. A restart execs the launcher the running nop started from, so without
// this a build there reaches nobody, however often nop is restarted. A machine with no copy there
// gets none: this only ever refreshes one that exists. Nor does a workspace that runs releases
// (scripts/install-release.sh): its nop updates itself from those, and a build dropped over it would
// take it off them.
//
// The new image is copied beside the old and swapped in by renaming, so the copy is never half
// written where the launcher looks. The old one is kept as ~/.local/opt/nop.previous to go back to.
// It writes .built-from-checkout into the image, naming this checkout, so the self-updater can tell
// this copy is someone's own build and not a release (see iondrive.nop.update.Installation).
tasks.register("installLocalCopy") {
    group = "distribution"
    description = "Replace the installed copy at ~/.local/opt/nop with this build's app image"
    dependsOn("createDistributable")

    val distDir = layout.buildDirectory.dir("compose/binaries/main/app/nop")
    val installDir = file("${System.getProperty("user.home")}/.local/opt/nop")
    val checkout = rootDir
    // Not from a linked worktree, for the reason installDesktopEntry gives.
    onlyIf { !checkout.resolve(".git").isFile && installDir.isDirectory }

    doLast {
        if (!installDir.resolve(".built-from-checkout").isFile) {
            println(
                "Not installing this build to $installDir: that is a release install, which updates itself " +
                    "from releases. scripts/install-release.sh --help says how to switch it back to builds.",
            )
            return@doLast
        }
        val dist = distDir.get().asFile
        // Every file under lib/app with its size. A change to the code renames the nop jar, so
        // equal listings mean the installed copy already holds this build.
        fun listing(root: File): Map<String, Long> = root.resolve("lib/app").walkTopDown()
            .filter { it.isFile }
            .associate { it.relativeTo(root).path to it.length() }
        if (listing(dist) == listing(installDir) &&
            installDir.resolve(".built-from-checkout").isFile
        ) {
            println("$installDir already holds this build")
            return@doLast
        }

        val staging = installDir.resolveSibling("${installDir.name}.installing")
        val previous = installDir.resolveSibling("${installDir.name}.previous")
        staging.deleteRecursively()
        // cp -a, not copyRecursively: the launcher and the runtime's binaries must stay executable,
        // and the runtime carries symlinks.
        val copy = ProcessBuilder("cp", "-a", dist.absolutePath, staging.absolutePath)
            .redirectErrorStream(true).start()
        val output = copy.inputStream.bufferedReader().readText()
        if (copy.waitFor() != 0) throw GradleException("could not copy $dist to $staging: $output")
        staging.resolve(".built-from-checkout").writeText(checkout.absolutePath + "\n")
        // The copy keeps the installed one's permissions on its top directory (often owner-only).
        Files.setPosixFilePermissions(staging.toPath(), Files.getPosixFilePermissions(installDir.toPath()))

        previous.deleteRecursively()
        Files.move(installDir.toPath(), previous.toPath(), StandardCopyOption.ATOMIC_MOVE)
        Files.move(staging.toPath(), installDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
        println("Installed $dist to $installDir (the old copy is $previous). Restart nop to run it.")
    }
}

// When this build began. The image stamp is dated to it rather than to when the build finished, so
// an edit that lands while the build is running still counts as not yet in the image.
val buildStartedAt = System.currentTimeMillis()

// Records that the app image holds the sources as they stood when this build began. The Claude Code
// hooks in .claude/ read it: a session that changed build inputs isn't let finish while the image is
// older than those changes. Runs whenever createDistributable does, including when that was up to
// date (an edit reverted leaves nothing to rebuild, and must still count as built), and not when it
// failed.
val stampImage = tasks.register("stampImage") {
    group = "distribution"
    description = "Mark the app image as built from the sources as of this build's start"
    val createDistributable = tasks.named("createDistributable")
    val stamp = layout.buildDirectory.file("nop-image.stamp")
    onlyIf { createDistributable.get().state.failure == null }
    doLast {
        val file = stamp.get().asFile
        file.parentFile.mkdirs()
        file.writeText("The app image was built from the sources as they stood at this file's mtime.\n")
        file.setLastModified(buildStartedAt)
    }
}
tasks.configureEach {
    if (name == "createDistributable") finalizedBy(stampImage)
}

// Keeps what jpackage's Linux launcher sends itself small enough to always arrive whole.
//
// The launcher forks; the child reads nop.cfg and writes every JVM argument to the parent down a pipe,
// and the parent takes it with one read() whose length it never checks (LinuxLauncher.c, JDK 21). With
// all 75 jars on the classpath that was over 8 KB. A pipe normally holds 64 KB, but the kernel gives a
// user with too many pipes open (fs.pipe-user-pages-soft) ones that hold 8, so the parent got half,
// took the uninitialised rest for pointers and died in setenv, before any of nop had run: that ended
// an update to 2.1.4 on 2026-12-22, and every terminal with it. So nop.cfg names one jar, holding
// nothing but a manifest that lists the real ones in the same order.
tasks.configureEach {
    if (name != "createDistributable" || !System.getProperty("os.name").startsWith("Linux")) return@configureEach
    val appDir = layout.buildDirectory.dir("compose/binaries/main/app/nop/lib/app")
    doLast {
        val app = appDir.get().asFile
        val cfg = app.resolve("nop.cfg")
        val prefix = "app.classpath=\$APPDIR/"
        val lines = cfg.readLines()
        val jars = lines.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
        if (jars.isEmpty() || lines.any { it.startsWith("app.classpath=") && !it.startsWith(prefix) }) {
            throw GradleException("$cfg does not list its classpath the way this build expects")
        }
        val manifest = Manifest()
        manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        manifest.mainAttributes[Attributes.Name.CLASS_PATH] = jars.joinToString(" ") { uri(it).rawPath.substringAfterLast('/') }
        ZipOutputStream(app.resolve("classpath.jar").outputStream()).use { zip ->
            // A fixed date, so the same jars make the same file and an update need not carry it.
            zip.putNextEntry(ZipEntry(JarFile.MANIFEST_NAME).apply { timeLocal = LocalDateTime.of(1980, 1, 1, 0, 0) })
            manifest.write(zip)
            zip.closeEntry()
        }
        val first = lines.indexOfFirst { it.startsWith(prefix) }
        val slim = lines.filterIndexed { i, line -> i == first || !line.startsWith(prefix) }
            .map { if (it.startsWith(prefix)) "${prefix}classpath.jar" else it }
        cfg.writeText(slim.joinToString("\n", postfix = "\n"))
        // Well under the 4 KB of a single page, with room for a long install path in each $APPDIR.
        if (cfg.length() > 2048) throw GradleException("$cfg is ${cfg.length()} bytes: too much for the launcher's pipe, see above")
    }
}

// Convenience: runs continuous mode + a desktop notification on every successful rebuild,
// so you can `./gradlew watch` once and forget about it. Continuous mode watches the inputs
// of installDesktopEntry (which transitively includes src/) and re-runs on save.
tasks.register("watch") {
    group = "distribution"
    description = "Print instructions for the auto-rebuild loop"
    doLast {
        println(
            """
            |Auto-rebuild loop (option B): run this in a terminal and leave it running —
            |
            |    ./gradlew --continuous installDesktopEntry
            |
            |Each save under src/ triggers an incremental rebuild + refreshes the launcher
            |binary at build/compose/binaries/main/app/nop/bin/nop, so the next click on the
            |menu icon picks up the change. Ctrl-C stops the loop.
            |
            |Or run `scripts/watch.sh` which does the same with a notify-send ping per build.
            """.trimMargin(),
        )
    }
}
