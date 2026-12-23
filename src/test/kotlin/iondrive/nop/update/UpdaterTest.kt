package iondrive.nop.update

import com.sun.net.httpserver.HttpServer
import iondrive.nop.LaunchArgs
import iondrive.nop.ipc.Handover
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class UpdaterTest {

    @TempDir
    lateinit var tmp: Path

    private val key: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val served = HashMap<String, ByteArray>()
    private val requested = mutableListOf<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val path = exchange.requestURI.path
            synchronized(requested) { requested += path }
            val body = served[path]
            if (body == null) {
                exchange.sendResponseHeaders(404, -1)
            } else {
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"

    @AfterTest
    fun stop() = server.stop(0)

    /** The temporary directory as it really is: on macOS, /var is a link to /private/var. */
    @BeforeTest
    fun real() {
        tmp = tmp.toRealPath()
    }

    // Not registering the test's bundles with the Mac's LaunchServices, which would list them as apps.
    private fun updater(platform: String = "linux-x64") =
        Updater(URI.create("$base/releases"), key.public, platform = platform, registerBundles = false)

    /** The releases the stand-in for GitHub lists, newest first, as JSON objects. */
    private val releases = mutableListOf<String>()

    /** Lists a release on the stand-in for GitHub, with [assets] (name to served path) and nothing else. */
    private fun list(version: String, assets: Map<String, String>, draft: Boolean = false, prerelease: Boolean = false) {
        val listed = assets.entries.joinToString(",") { (name, path) -> """{"name":"$name","browser_download_url":"$base$path"}""" }
        releases.add(0, """{"tag_name":"v$version","draft":$draft,"prerelease":$prerelease,"assets":[$listed]}""")
        served["/releases"] = releases.joinToString(",", "[", "]").toByteArray()
    }

    /** A launcher that answers the probe as [version] adopting [adopts], or as [behaviour] says. */
    private fun launcherScript(version: String, adopts: Set<Int>, behaviour: String = "answers") = when (behaviour) {
        "answers" -> """
            #!/bin/sh
            if [ "${'$'}1" = "--update-probe" ]; then
              echo "nop-update-probe version=$version handover=${adopts.max()} adopts=${adopts.sorted().joinToString(",")}"
              exit 0
            fi
            echo "launcher $version"
        """.trimIndent()
        "too old" -> "#!/bin/sh\necho \"nop: unknown option: ${'$'}1\"\nexit 2\n"
        "segfault" -> "#!/bin/sh\nkill -SEGV ${'$'}${'$'}\n"
        else -> "#!/bin/sh\necho 'cannot start'\nexit 1\n"
    }

    /** An app image of [version]: a launcher, the app jar with its stamp, a dependency. */
    private fun image(
        dir: Path,
        version: String,
        adopts: Set<Int> = setOf(Handover.VERSION),
        launcher: String = "answers",
        library: String = "a dependency",
    ): Path {
        dir.resolve("bin").createDirectories()
        dir.resolve("bin/nop").writeText(launcherScript(version, adopts, launcher))
        Files.setPosixFilePermissions(dir.resolve("bin/nop"), PosixFilePermissions.fromString("rwxr-xr-x"))
        dir.resolve("lib/app").createDirectories()
        writeJar(dir.resolve("lib/app/library.jar"), "library.txt", library)
        writeJar(dir.resolve("lib/app/nop-$version.jar"), BuildInfo.RESOURCE_PATH, "version=$version\nhandover=${adopts.max()}\n")
        return dir
    }

    /** A macOS app bundle of [version], laid out as jpackage lays one out. */
    private fun bundle(dir: Path, version: String, launcher: String = "answers"): Path {
        dir.resolve("Contents/MacOS").createDirectories()
        dir.resolve("Contents/MacOS/nop").writeText(launcherScript(version, setOf(Handover.VERSION), launcher))
        Files.setPosixFilePermissions(dir.resolve("Contents/MacOS/nop"), PosixFilePermissions.fromString("rwxr-xr-x"))
        dir.resolve("Contents/Info.plist").writeText("<plist>$version</plist>\n")
        dir.resolve("Contents/app").createDirectories()
        writeJar(dir.resolve("Contents/app/library.jar"), "library.txt", "a dependency")
        writeJar(dir.resolve("Contents/app/nop-$version.jar"), BuildInfo.RESOURCE_PATH, "version=$version\nhandover=${Handover.VERSION}\n")
        return dir
    }

    private fun writeJar(path: Path, entry: String, text: String) {
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            // The delta reuses this dependency by hash, even when the images are created at different times.
            zip.putNextEntry(ZipEntry(entry).apply { time = 0L })
            zip.write(text.toByteArray())
            zip.closeEntry()
        }
    }

    private fun libraryContents(image: Path): String =
        ZipFile(image.resolve("lib/app/library.jar").toFile()).use { jar ->
            jar.getInputStream(jar.getEntry("library.txt")).bufferedReader().use { it.readText() }
        }

    /** The install a release nop runs from: home `opt/nop`, as a directory of its own. */
    private fun install(version: String = "1.0.0"): Path = image(tmp.resolve("opt/nop"), version)

    private fun place(image: Path, version: String, home: Path = tmp.resolve("opt/nop"), system: Boolean = false) =
        SelfUpdate.Place(image, home, Version.parse(version)!!, system)

    private fun tar(dir: Path, archive: Path, vararg members: String) {
        val tar = ProcessBuilder(listOf("tar", "-czf", archive.toString(), "-C", dir.toString()) + members).start()
        assertEquals(0, tar.waitFor())
    }

    /**
     * Publishes release [version] on the stand-in for GitHub: its image as a tarball, with a signed
     * manifest. [alter] changes the image after the manifest is written, as a tampered tarball would
     * be. [deltaFiles], when given, also publishes a delta holding only those files.
     */
    private fun publish(
        version: String = "9.9.9",
        adopts: Set<Int> = setOf(Handover.VERSION),
        launcher: String = "answers",
        signer: KeyPair = key,
        platform: String = "linux-x64",
        manifestName: String = "update-$platform.json",
        deltaFiles: List<String>? = null,
        alter: (Path) -> Unit = {},
    ) {
        val root = tmp.resolve("release-$version")
        val mac = UpdateManifest.isMac(platform)
        val top = if (mac) "nop.app" else "nop"
        val image = if (mac) bundle(root.resolve(top), version, launcher) else image(root.resolve(top), version, adopts, launcher)
        val files = Files.walk(image).use { s -> s.filter { Files.isRegularFile(it) }.sorted().toList() }.joinToString(",\n") { f ->
            val rel = image.relativize(f).joinToString("/")
            """{"path":"$rel","sha256":"${sha256(Files.readAllBytes(f))}","size":${Files.size(f)},"executable":${Files.isExecutable(f)}}"""
        }
        alter(image)
        val archive = root.resolve("nop-$version.tar.gz")
        tar(root, archive, top)
        val bytes = Files.readAllBytes(archive)
        val assets = linkedMapOf<String, ByteArray>()
        val delta = deltaFiles?.let { list ->
            val d = root.resolve("nop-$version-delta.tar.gz")
            tar(root, d, *list.map { "$top/$it" }.toTypedArray())
            val db = Files.readAllBytes(d)
            assets["nop-$version-delta.tar.gz"] = db
            ""","delta":{"from":"9.9.8","name":"nop-$version-delta.tar.gz","sha256":"${sha256(db)}","size":${db.size},"root":"$top"}"""
        }.orEmpty()
        val manifest = """
            {"format":1,"version":"$version","platform":"$platform",
             "archive":{"name":"nop-$version.tar.gz","sha256":"${sha256(bytes)}","size":${bytes.size},"root":"$top"},
             "files":[$files]$delta}
        """.trimIndent().toByteArray()
        val signature = Signature.getInstance("Ed25519").run {
            initSign(signer.private)
            update(manifest)
            sign()
        }
        assets[manifestName] = manifest
        assets["$manifestName.sig"] = signature
        assets["nop-$version.tar.gz"] = bytes
        assets.forEach { (name, body) -> served["/assets/$version/$name"] = body }
        list(version, assets.keys.associateWith { "/assets/$version/$it" })
    }

    private fun sha256(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun leftovers(home: Path) =
        Files.list(home.parent).use { s -> s.toList() }.map { it.fileName.toString() }.filter { it.endsWith(".download") || it.endsWith(".unpacking") }

    @Test
    fun `a signed release is staged as a version of its own, leaving the install alone`() {
        val home = install()
        publish()
        val updater = updater()

        val staged = updater.stage(home, updater.latest())

        assertEquals(tmp.resolve("opt/nop-9.9.9"), staged.dir)
        assertEquals(Version(9, 9, 9), staged.version)
        assertEquals(setOf(Handover.VERSION), staged.adopts)
        assertFalse(staged.tried)
        assertTrue(Files.isExecutable(staged.launcher))
        assertTrue("launcher 1.0.0" in home.resolve("bin/nop").readText(), "staging leaves the running install alone")
        assertEquals(emptyList(), leftovers(home))
        assertEquals(listOf(staged), updater.images(home))
    }

    @Test
    fun `a newer release whose build for this platform failed does not hide the last one that has an update`() {
        val home = install()
        publish("9.9.8")
        list("9.9.9", mapOf("nop-9.9.9.dmg" to "/assets/9.9.9/nop-9.9.9.dmg", "nop-9.9.9.msi" to "/assets/9.9.9/nop-9.9.9.msi"))
        val updater = updater()

        val latest = updater.latest()

        assertEquals(Version(9, 9, 8), latest.version)
        assertEquals(Version(9, 9, 8), updater.stage(home, latest).version)
    }

    @Test
    fun `drafts and prereleases are not offered, and the newest version wins whatever order they are listed in`() {
        publish("9.9.7")
        publish("9.9.9")
        publish("9.9.8")
        val updater = updater()
        assertEquals(Version(9, 9, 9), updater.latest().version)

        val newest = mapOf("update-linux-x64.json" to "/assets/9.9.9/update-linux-x64.json", "update-linux-x64.json.sig" to "/assets/9.9.9/update-linux-x64.json.sig")
        list("10.0.0", newest, draft = true)
        list("10.0.1", newest, prerelease = true)
        assertEquals(Version(9, 9, 9), updater.latest().version)
    }

    @Test
    fun `with no release carrying an update for this platform, the check says so`() {
        list("9.9.9", mapOf("nop-9.9.9.msi" to "/assets/9.9.9/nop-9.9.9.msi"))

        val refused = assertFailsWith<UpdateException> { updater().latest() }

        assertTrue("no published release has a signed update for linux-x64" in refused.message!!, refused.message)
    }

    @Test
    fun `a manifest signed with any other key is refused, and nothing is downloaded`() {
        val home = install()
        publish(signer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair())
        val updater = updater()

        val refused = assertFailsWith<UpdateException> { updater.stage(home, updater.latest()) }

        assertTrue("not signed" in refused.message!!, refused.message)
        assertTrue(requested.none { it.endsWith(".tar.gz") })
        assertEquals(emptyList(), updater.images(home))
    }

    @Test
    fun `an update that differs from its signed manifest is refused`() {
        val home = install()
        publish(alter = { image -> image.resolve("lib/app/library.jar").writeText("something else") })
        val updater = updater()

        assertFailsWith<UpdateException> { updater.stage(home, updater.latest()) }

        assertEquals(emptyList(), updater.images(home))
        assertEquals(emptyList(), leftovers(home))
    }

    @Test
    fun `a file the manifest does not list is refused`() {
        val home = install()
        publish(alter = { image -> image.resolve("lib/app/extra.jar").writeText("unlisted") })
        val updater = updater()

        val refused = assertFailsWith<UpdateException> { updater.stage(home, updater.latest()) }

        assertTrue("extra.jar" in refused.message!!, refused.message)
    }

    @Test
    fun `an update whose launcher does not start is refused`() {
        val home = install()
        publish(launcher = "broken")
        val updater = updater()

        val refused = assertFailsWith<UpdateException> { updater.stage(home, updater.latest()) }

        assertTrue("does not start" in refused.message!!, refused.message)
        assertEquals(emptyList(), updater.images(home))
    }

    @Test
    fun `an update whose launcher crashes says which signal it died of`() {
        val home = install()
        publish(launcher = "segfault")
        val updater = updater()

        val refused = assertFailsWith<UpdateException> { updater.stage(home, updater.latest()) }

        assertTrue("crashed with signal 11 (SIGSEGV) without printing anything" in refused.message!!, refused.message)
        assertEquals("exited 2", UpdateProbe.ended(2))
        assertEquals("crashed with signal 6 (SIGABRT)", UpdateProbe.ended(134))
    }

    @Test
    fun `a build older than the probe says what it adopts in its jar`() {
        val home = install()
        publish(launcher = "too old", manifestName = Updater.MANIFEST)
        val updater = updater()

        val staged = updater.stage(home, updater.latest())

        assertEquals(setOf(Handover.VERSION), staged.adopts)
    }

    @Test
    fun `with a delta, only it is downloaded and the rest comes from the running install`() {
        val home = install()
        // The running install's dependency is the release's, so only the app jar and launcher differ.
        publish(deltaFiles = listOf("bin/nop", "lib/app/nop-9.9.9.jar"))
        val updater = updater()

        val staged = updater.stage(home, updater.latest(), reuse = listOf(home))

        assertTrue(requested.any { it.endsWith("-delta.tar.gz") })
        assertTrue(requested.none { it.endsWith("/nop-9.9.9.tar.gz") }, "the whole tarball is not downloaded")
        assertEquals("a dependency", libraryContents(staged.dir))
        assertTrue("launcher 9.9.9" in staged.dir.resolve("bin/nop").readText())
    }

    @Test
    fun `a delta the local files cannot complete falls back to the whole tarball`() {
        val home = image(tmp.resolve("opt/nop"), "1.0.0", library = "an older dependency")
        publish(deltaFiles = listOf("bin/nop", "lib/app/nop-9.9.9.jar"))
        val updater = updater()

        val staged = updater.stage(home, updater.latest(), reuse = listOf(home))

        assertTrue(requested.any { it.endsWith("/nop-9.9.9.tar.gz") })
        assertEquals("a dependency", libraryContents(staged.dir))
    }

    @Test
    fun `a restart starts the staged version from its own directory, and the home moves once it is up`() {
        val home = install()
        publish()
        val updater = updater()
        updater.stage(home, updater.latest())
        val old = place(home, "1.0.0")

        val target = SelfUpdate.restartTarget(old, updater)

        assertEquals(tmp.resolve("opt/nop-9.9.9/bin/nop"), target)
        assertTrue(Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS), "nothing moves until the new version is up")

        // The new version, started from its own directory, comes up.
        val new = place(tmp.resolve("opt/nop-9.9.9"), "9.9.9")
        SelfUpdate.markHealthy(new, updater)

        assertTrue(Files.isSymbolicLink(home))
        assertEquals(tmp.resolve("opt/nop-9.9.9").toRealPath(), home.toRealPath())
        assertTrue("launcher 1.0.0" in tmp.resolve("opt/nop-1.0.0/bin/nop").readText(), "the old install is kept, as its version")
        assertTrue(updater.images(home).single { it.version == Version(9, 9, 9) }.healthy)
        assertNull(SelfUpdate.restartTarget(new, updater), "nothing newer to start")
    }

    @Test
    fun `a version that never comes up is marked failed by the next start, and not tried again`() {
        val home = install()
        publish()
        val updater = updater()
        updater.stage(home, updater.latest())
        val old = place(home, "1.0.0")
        assertNotNull(SelfUpdate.restartTarget(old, updater))

        SelfUpdate.noteStarted(place(tmp.resolve("opt/nop-9.9.9"), "9.9.9"), updater)

        // 9.9.9 died before it was up: the next start is 1.0.0 again, since the home never moved.
        val back = SelfUpdate.noteFailedStarts(old, updater) { _, _, _ -> null }!!
        assertEquals(Version(9, 9, 9), back.version)
        assertFalse(back.retried)

        val image = updater.images(home).single()
        assertTrue(image.failed)
        assertEquals(back.reason, image.failure)
        assertFalse(image.launcher.exists(), "a failed version keeps only its markers")
        assertTrue(Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS))
        assertNull(SelfUpdate.restartTarget(old, updater))
        assertNull(SelfUpdate.redirectAtStart(old, updater, automatic = true))
    }

    private val launcherCrash = CrashRecord(
        42, "SIGSEGV",
        listOf(CrashRecord.Frame("setenv", "libc.so.6", "0x41789"), CrashRecord.Frame("jvmLauncherStartJvm", "nop", "0x233c")),
    )

    @Test
    fun `a version whose launcher died is not given up on, and is tried again by a start but not a restart`() {
        val home = install()
        publish()
        val updater = updater()
        updater.stage(home, updater.latest())
        val old = place(home, "1.0.0")
        assertNotNull(SelfUpdate.restartTarget(old, updater, handover = true))

        var asked: Pair<Long?, Path>? = null
        val back = SelfUpdate.noteFailedStarts(old, updater) { pid, exe, _ -> asked = pid to exe; launcherCrash }!!

        assertEquals(ProcessHandle.current().pid() to tmp.resolve("opt/nop-9.9.9/bin/nop"), asked)
        assertTrue(back.retried)
        assertEquals("SIGSEGV in setenv (libc.so.6 + 0x41789) ← jvmLauncherStartJvm (nop + 0x233c), core of pid 42", back.reason)
        val image = updater.images(home).single()
        assertFalse(image.failed || image.tried)
        assertTrue(image.launcher.exists(), "its files stay")

        assertNull(SelfUpdate.restartTarget(old, updater, handover = true), "not with terminals to lose")
        val dead = UpdateProbe.Outcome.Failed("it crashed with signal 11 (SIGSEGV)")
        assertNull(SelfUpdate.redirectAtStart(old, updater, automatic = true) { dead }, "a launcher that still dies costs no start")
        assertEquals(image.launcher, SelfUpdate.redirectAtStart(old, updater, automatic = true) { UpdateProbe.Outcome.TooOld })

        SelfUpdate.check(old, updater)
        assertNull(SelfUpdate.noteFailedStarts(old, updater) { _, _, _ -> launcherCrash }?.takeIf { !it.retried })
        SelfUpdate.check(old, updater)
        val ready = SelfUpdate.status as SelfUpdate.Status.Ready
        assertFalse(ready.atRestart)
        assertEquals(back.reason, ready.launcherDeath)
        SelfUpdate.status = SelfUpdate.Status.Idle
    }

    @Test
    fun `a core from the launcher outranks the marker, and one from the JVM is the version's own failure`() {
        val home = install()
        publish()
        val updater = updater()
        updater.stage(home, updater.latest())
        val old = place(home, "1.0.0")
        val new = place(tmp.resolve("opt/nop-9.9.9"), "9.9.9")

        // nop ran, exec'd its launcher again to change cgroup, and that one died.
        SelfUpdate.restartTarget(old, updater)
        SelfUpdate.noteStarted(new, updater)
        assertTrue(SelfUpdate.noteFailedStarts(old, updater) { _, _, _ -> launcherCrash }!!.retried)

        SelfUpdate.redirectAtStart(old, updater, automatic = true) { UpdateProbe.Outcome.TooOld }
        val jvm = CrashRecord(42, "SIGABRT", listOf(CrashRecord.Frame(null, "libjvm.so", "0x10"), CrashRecord.Frame("main", "nop", "0x167c")))
        assertFalse(SelfUpdate.noteFailedStarts(old, updater) { _, _, _ -> jvm }!!.retried)
        SelfUpdate.check(old, updater)
        assertTrue("SIGABRT" in (SelfUpdate.status as SelfUpdate.Status.Failed).reason)
        SelfUpdate.status = SelfUpdate.Status.Idle
    }

    @Test
    fun `an update that cannot take over the terminals waits for a start rather than a restart`() {
        val home = install()
        publish(adopts = setOf(Handover.VERSION + 1))
        val updater = updater()
        updater.stage(home, updater.latest())
        val old = place(home, "1.0.0")

        assertNull(SelfUpdate.restartTarget(old, updater, handover = true))
        assertEquals(tmp.resolve("opt/nop-9.9.9/bin/nop"), SelfUpdate.redirectAtStart(old, updater, automatic = true))
    }

    @Test
    fun `where a restart ends the terminals anyway, any update starts at a restart`() {
        val home = install()
        publish(adopts = setOf(Handover.VERSION + 1))
        val updater = updater()
        updater.stage(home, updater.latest())

        assertEquals(tmp.resolve("opt/nop-9.9.9/bin/nop"), SelfUpdate.restartTarget(place(home, "1.0.0"), updater, handover = false))
    }

    @Test
    fun `a start never goes back to the version it runs from, whatever its build says it is`() {
        val home = install()
        val updater = updater()
        publish(version = "9.9.9")
        val nine = updater.stage(home, updater.latest())
        updater.mark(nine.dir, Updater.TRIED)
        updater.mark(nine.dir, Updater.HEALTHY)

        // A build in nop-9.9.9 that says it is 1.0.0 is still 9.9.9 here: nothing to go on to.
        assertNull(SelfUpdate.redirectAtStart(place(nine.dir, "1.0.0"), updater, automatic = true))
        assertNull(SelfUpdate.restartTarget(place(nine.dir, "1.0.0"), updater))
    }

    @Test
    fun `a start does not take up a staged version when the checks are off`() {
        val home = install()
        publish()
        val updater = updater()
        updater.stage(home, updater.latest())

        assertNull(SelfUpdate.redirectAtStart(place(home, "1.0.0"), updater, automatic = false))
    }

    @Test
    fun `a package install keeps its versions in the user's home and puts that in the menu`() {
        val system = image(tmp.resolve("system/nop"), "1.0.0")
        val home = tmp.resolve("user/.local/opt/nop")
        publish()
        val updater = updater()
        updater.stage(home, updater.latest(), reuse = listOf(system))
        val old = place(system, "1.0.0", home = home, system = true)

        assertEquals(tmp.resolve("user/.local/opt/nop-9.9.9/bin/nop"), SelfUpdate.redirectAtStart(old, updater, automatic = true))
        val applications = tmp.resolve("user/.local/share/applications")
        SelfUpdate.markHealthy(place(tmp.resolve("user/.local/opt/nop-9.9.9"), "9.9.9", home = home, system = true), updater, applications)

        assertTrue(Files.isSymbolicLink(home))
        assertTrue("Exec=$home/bin/nop" in applications.resolve(DesktopEntry.NAME).readText())
        // An older launcher of the package goes on to it at its next start.
        assertEquals(home.resolve("bin/nop").toRealPath(), SelfUpdate.redirectAtStart(old, updater, automatic = true)?.toRealPath())
    }

    @Test
    fun `a checkout's build installed for launchers can be switched to releases`() {
        val home = install()
        home.resolve(Installation.BUILT_FROM).writeText("/home/dev/nop\n")
        publish()
        val updater = updater()
        val build = assertNotNull(SelfUpdate.switchable(home.resolve("bin/nop"), Version(1, 0, 0)))
        try {
            SelfUpdate.switchToReleases(build, updater)
            assertEquals(SelfUpdate.Status.Ready(Version(9, 9, 9), atRestart = true), SelfUpdate.status)
            val staged = updater.images(home).single()
            assertTrue(Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS), "nothing moves before the restart")

            // The restart points the home at the release and starts it; the build is kept beside it.
            assertEquals(staged.launcher, SelfUpdate.switchTarget(build, staged, updater))
            assertTrue(Files.isSymbolicLink(home))
            assertEquals(staged.dir.toRealPath(), home.toRealPath())
            assertTrue(tmp.resolve("opt/nop.build").resolve(Installation.BUILT_FROM).exists(), "the build is kept")

            // The release that comes up is an ordinary release install from then on.
            val release = assertIs<SelfUpdate.Located.At>(SelfUpdate.locate(staged.launcher, Version(9, 9, 9), tmp, LINUX)).place
            assertEquals(home, release.home)
            SelfUpdate.markHealthy(release, updater)
            assertTrue(updater.images(home).single().healthy)
        } finally {
            SelfUpdate.status = SelfUpdate.Status.Idle
        }
    }

    @Test
    fun `only a checkout's build installed for launchers is offered the switch`() {
        val release = install()
        assertNull(SelfUpdate.switchable(release.resolve("bin/nop"), Version(1, 0, 0)), "a release updates already")
        tmp.resolve("work/.git").createDirectories().resolve("HEAD").writeText("ref: refs/heads/main\n")
        val inCheckout = image(tmp.resolve("work/build/app/nop"), "1.0.0")
        assertNull(SelfUpdate.switchable(inCheckout.resolve("bin/nop"), Version(1, 0, 0)), "a build in its checkout is that checkout's")
    }

    @Test
    fun `an install is located by its launcher`() {
        val legacy = install()
        val located = assertIs<SelfUpdate.Located.At>(SelfUpdate.locate(legacy.resolve("bin/nop"), Version(1, 0, 0), tmp, LINUX))
        assertEquals(legacy, located.place.home)

        val versioned = image(tmp.resolve("opt/nop-2.0.0"), "2.0.0")
        val next = assertIs<SelfUpdate.Located.At>(SelfUpdate.locate(versioned.resolve("bin/nop"), Version(2, 0, 0), tmp, LINUX))
        assertEquals(legacy, next.place.home)
        assertFalse(next.place.system)

        legacy.resolve(Installation.BUILT_FROM).writeText("/home/dev/nop\n")
        assertIs<SelfUpdate.Located.Nowhere>(SelfUpdate.locate(versioned.resolve("bin/nop"), Version(2, 0, 0), tmp, LINUX))
    }

    @Test
    fun `an install in a directory the user cannot write gets a home of the user's own`() {
        val system = image(tmp.resolve("system/nop"), "1.0.0")
        Files.setPosixFilePermissions(system.parent, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            val located = assertIs<SelfUpdate.Located.At>(SelfUpdate.locate(system.resolve("bin/nop"), Version(1, 0, 0), tmp.resolve("user"), LINUX))
            assertEquals(tmp.resolve("user/.local/opt/nop"), located.place.home)
            assertTrue(located.place.system)
        } finally {
            Files.setPosixFilePermissions(system.parent, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    @Test
    fun `the platform is Linux x64 or an Apple silicon Mac, and nothing else updates itself`() {
        assertEquals("linux-x64", UpdateManifest.currentPlatform("Linux", "amd64"))
        assertEquals(MAC, UpdateManifest.currentPlatform("Mac OS X", "aarch64"))
        assertNull(UpdateManifest.currentPlatform("Mac OS X", "x86_64"), "the macOS release is arm64 only")
        assertNull(UpdateManifest.currentPlatform("Windows 11", "amd64"))

        val install = install()
        val windows = assertIs<SelfUpdate.Located.Nowhere>(SelfUpdate.locate(install.resolve("bin/nop"), Version(1, 0, 0), tmp, null))
        assertTrue("releases page" in windows.reason, windows.reason)
    }

    @Test
    fun `a macOS install keeps its versions in the user's Library and is replaced by one that came up`() {
        val installed = bundle(tmp.resolve("Applications/nop.app"), "1.0.0")
        val user = tmp.resolve("user")
        val old = assertIs<SelfUpdate.Located.At>(
            SelfUpdate.locate(installed.resolve("Contents/MacOS/nop"), Version(1, 0, 0), user, MAC),
        ).place
        val home = user.resolve("Library/Application Support/nop/nop.app")
        assertEquals(installed, old.image)
        assertEquals(home, old.home)
        assertEquals(installed, old.installed)
        assertFalse(old.system)
        SelfUpdate.rememberInstalled(old)

        publish(platform = MAC)
        val updater = updater(MAC)
        val staged = updater.stage(home, updater.latest(), reuse = listOf(installed))
        assertEquals(user.resolve("Library/Application Support/nop/nop-9.9.9.app"), staged.dir)
        assertEquals(staged.dir.resolve("Contents/MacOS/nop"), staged.launcher)
        assertEquals(listOf(staged.dir), updater.images(home).map { it.dir })

        // A restart starts it from where it was staged, and the bundle in Applications is left alone.
        assertEquals(staged.launcher, SelfUpdate.restartTarget(old, updater, handover = false))
        assertTrue("launcher 1.0.0" in installed.resolve("Contents/MacOS/nop").readText())

        // Started from there, it knows which bundle the user starts, and once it is up it replaces it.
        val new = assertIs<SelfUpdate.Located.At>(SelfUpdate.locate(staged.launcher, Version(9, 9, 9), user, MAC)).place
        assertEquals(installed, new.installed)
        SelfUpdate.markHealthy(new, updater)

        assertNull(SelfUpdate.installProblem)
        assertTrue("launcher 9.9.9" in installed.resolve("Contents/MacOS/nop").readText(), "the installed bundle is 9.9.9")
        assertEquals(
            "a dependency",
            ZipFile(installed.resolve("Contents/app/library.jar").toFile()).use { jar ->
                jar.getInputStream(jar.getEntry("library.txt")).bufferedReader().use { it.readText() }
            },
        )
        assertEquals(
            listOf("nop.app"),
            Files.list(installed.parent).use { s -> s.toList() }.map { it.fileName.toString() },
            "nothing is left beside it",
        )
        assertTrue(Files.isExecutable(installed.resolve("Contents/MacOS/nop")))
        // A start of the installed bundle is 9.9.9, with nothing newer to go on to.
        val after = assertIs<SelfUpdate.Located.At>(
            SelfUpdate.locate(installed.resolve("Contents/MacOS/nop"), Version(9, 9, 9), user, MAC),
        ).place
        assertNull(SelfUpdate.redirectAtStart(after, updater, automatic = true))
    }

    @Test
    fun `a macOS bundle nop may not replace starts the version that came up instead`() {
        val installed = bundle(tmp.resolve("Applications/nop.app"), "1.0.0")
        val user = tmp.resolve("user")
        val old = assertIs<SelfUpdate.Located.At>(
            SelfUpdate.locate(installed.resolve("Contents/MacOS/nop"), Version(1, 0, 0), user, MAC),
        ).place
        SelfUpdate.rememberInstalled(old)
        publish(platform = MAC)
        val updater = updater(MAC)
        val staged = updater.stage(old.home, updater.latest(), reuse = listOf(installed))
        assertEquals(staged.launcher, SelfUpdate.restartTarget(old, updater, handover = false))

        val applications = installed.parent
        Files.setPosixFilePermissions(applications, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            val new = assertIs<SelfUpdate.Located.At>(SelfUpdate.locate(staged.launcher, Version(9, 9, 9), user, MAC)).place
            SelfUpdate.markHealthy(new, updater)

            assertNotNull(SelfUpdate.installProblem)
            assertTrue("launcher 1.0.0" in installed.resolve("Contents/MacOS/nop").readText(), "left as it was")
            assertTrue(updater.images(old.home).single().healthy)
            // The old bundle's next start goes on to 9.9.9 where it was staged.
            assertEquals(staged.launcher, SelfUpdate.redirectAtStart(old, updater, automatic = true))
        } finally {
            Files.setPosixFilePermissions(applications, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    @Test
    fun `on macOS two directories swap in one step, and elsewhere nothing moves`() {
        val a = tmp.resolve("a").createDirectories().also { it.resolve("which").writeText("a") }
        val b = tmp.resolve("b").createDirectories().also { it.resolve("which").writeText("b") }
        val swapped = iondrive.nop.terminal.Posix.swap(a.toString(), b.toString())

        assertEquals(System.getProperty("os.name").startsWith("Mac"), swapped)
        assertEquals(if (swapped) "b" else "a", a.resolve("which").readText())
        assertEquals(if (swapped) "a" else "b", b.resolve("which").readText())
    }

    @Test
    fun `the probe's answer parses, and the flag is a launch of its own`() {
        assertEquals(
            UpdateProbe.Answer(Version(1, 2, 6), 2, setOf(1, 2)),
            UpdateProbe.parse("noise\nnop-update-probe version=1.2.6 handover=2 adopts=1,2\n"),
        )
        assertNull(UpdateProbe.parse("nop: unknown option: --update-probe"))
        assertEquals(LaunchArgs.UpdateProbe, LaunchArgs.parse(arrayOf(UpdateProbe.FLAG)))
        assertIs<LaunchArgs.Invalid>(LaunchArgs.parse(arrayOf(UpdateProbe.FLAG, "/tmp")))
        assertEquals(UpdateProbe.parse(UpdateProbe.answer())?.adopts, Handover.ADOPTS)
    }

    @Test
    fun `files put in place of the runtime's are told from it, whatever the path`() {
        val install = tmp.resolve("opt/nop").createDirectories()
        val helper = install.resolve("jspawnhelper").also { it.writeText("this runtime's") }
        val atStart = RuntimeFiles.identity(helper)

        assertEquals(atStart, RuntimeFiles.identity(helper), "unchanged")
        // Another install moved into place at the same path, as an install script or a build does.
        val other = tmp.resolve("opt/nop-2").createDirectories()
        other.resolve("jspawnhelper").writeText("another runtime's")
        Files.move(install, tmp.resolve("opt/nop.old"))
        Files.createSymbolicLink(install, other)

        assertFalse(atStart == RuntimeFiles.identity(helper))
    }

    @Test
    fun `this build stamps the handover it adopts`() {
        assertEquals(Handover.VERSION, BuildInfo.handover)
    }

    private companion object {
        const val LINUX = "linux-x64"
        const val MAC = UpdateManifest.MACOS_ARM64
    }
}
