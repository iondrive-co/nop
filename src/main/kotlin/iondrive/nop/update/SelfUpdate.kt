package iondrive.nop.update

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import iondrive.nop.Log
import iondrive.nop.Settings
import iondrive.nop.ipc.Handover
import iondrive.nop.ipc.Restart
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps a nop installed from a release up to date.
 *
 * Every hour it asks GitHub for the newest release with an update for this platform
 * ([Updater.latest]), and when that is newer than this build it
 * stages it beside the install as a version of its own ([Updater]). The next restart starts that
 * version, handing the running agents and terminals over to it as any restart does — or, when its
 * build cannot take those over, the next start does ([redirectAtStart]). The install's home moves to
 * the new version only once it has come up ([markHealthy]); one that never does is marked failed by
 * the next start, which is the old version again because the home never moved. One whose launcher died
 * before any of its code ran is not to blame for that, and the next start from scratch tries it again
 * ([noteFailedStarts]).
 *
 * Only a release install is updated: a build from a checkout, or a copy of one (see [Installation]),
 * is updated by rebuilding, and nop asks GitHub nothing on its behalf. A release installed somewhere
 * the user cannot write, such as a package's `/opt/nop`, gets its versions under
 * `~/.local/opt/nop` instead, and a start of the old one goes on to the newest of those.
 *
 * On macOS the install is an app bundle the user put somewhere, usually `/Applications/nop.app`. Its
 * versions are bundles under `~/Library/Application Support/nop`, and a restart starts the new one
 * from there as it does on Linux; there is no handover, so the terminals end as at any restart there.
 * Once it has come up it is copied over the installed bundle ([Updater.install]), so the Dock and
 * Finder start it from then on. Where macOS does not let nop change that bundle, a start of it goes
 * on to the newest version under the user's home instead, as a package install's does on Linux.
 */
object SelfUpdate {

    sealed interface Status {
        /** Not looked yet. */
        data object Idle : Status

        /** This nop is not updated from releases, for [reason]. */
        data class Off(val reason: String) : Status

        /** The user turned the checks off. */
        data object Disabled : Status

        data object Checking : Status

        /** This build is the latest release, or newer. */
        data object Current : Status

        data class Downloading(val version: Version, val done: Long, val total: Long) : Status

        /**
         * [version] is staged. [atRestart] says whether the next restart starts it with every
         * terminal carried over; when not, it starts at nop's next start instead. [launcherDeath] is
         * how its launcher died when it was last started, if that is why.
         */
        data class Ready(val version: Version, val atRestart: Boolean, val launcherDeath: String? = null) : Status

        /** The last check failed, for [reason]; the next one tries again. */
        data class Failed(val reason: String) : Status
    }

    /** What the updater is doing, for the UI. Compose state; written from the updater's own thread. */
    var status: Status by mutableStateOf(Status.Idle)
        internal set

    /** A version that was started and never came up, [reason] being why, and whether it is started again. */
    data class RolledBack(val version: Version, val reason: String, val retried: Boolean)

    /** The version this start found had been tried and never came up, so nop went back from it. */
    var rolledBack: RolledBack? by mutableStateOf(null)
        private set

    /** Why a version that came up could not be copied over the app bundle the user starts, on macOS. */
    var installProblem: String? by mutableStateOf(null)
        private set

    /** Whether the checks run (see [Settings.loadAutoUpdate]). Compose state. */
    var automatic: Boolean by mutableStateOf(true)
        private set

    /** This build as nop shows it: its version, marked `-dev` when it is someone's own build. */
    val label: String by lazy {
        val version = BuildInfo.version?.toString() ?: return@lazy "dev"
        if (Installation.isOwnBuild(Restart.launcher())) "$version-dev" else version
    }

    /** Where this nop runs from, and where its versions go. */
    internal data class Place(
        /** The image this nop started from: the directory holding `bin/nop`. */
        val image: Path,
        /** The path launchers name, which is (or becomes) a link to the version that runs. */
        val home: Path,
        val version: Version,
        /** A home of the user's own standing in for an install they cannot write to. */
        val system: Boolean,
        /**
         * On macOS, the app bundle the user installed and starts nop from, which a version that came
         * up is copied over. Null elsewhere, and when it is not known.
         */
        val installed: Path? = null,
    )

    internal sealed interface Located {
        data class At(val place: Place) : Located
        data class Nowhere(val reason: String) : Located
    }

    private val located: Located by lazy {
        locate(Restart.launcher(), BuildInfo.version, Path.of(System.getProperty("user.home")))
    }

    private val updater by lazy { Updater() }
    private val started = AtomicBoolean(false)
    private var scheduled: ScheduledFuture<*>? = null
    private val executor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "nop-update").apply { isDaemon = true }
    }

    /**
     * Where an install whose launcher is [launcher] keeps its versions, or why it is not updated.
     * The image is the launcher's real directory; its home is the link beside it that the image's
     * name says it is a version of (`nop-1.2.6` is a version of `nop`), else the image itself.
     */
    internal fun locate(
        launcher: Path?,
        version: Version?,
        userHome: Path,
        platform: String? = UpdateManifest.currentPlatform(),
    ): Located {
        val installation = Installation.of(launcher, version)
        if (installation !is Installation.Release) return Located.Nowhere((installation as Installation.NotUpdatable).reason)
        platform ?: return Located.Nowhere("nop updates itself only on Linux and on Macs with Apple silicon; install new versions from the releases page")
        if (UpdateManifest.isMac(platform)) return locateBundle(installation, userHome)
        val real = runCatching { installation.launcher.toRealPath() }.getOrElse { installation.launcher.toAbsolutePath().normalize() }
        val image = real.parent?.parent ?: return Located.Nowhere("nop's launcher is not in an app image")
        val parent = image.parent ?: return Located.Nowhere("nop's image has no directory to put versions beside")
        val home = if (Files.isWritable(parent)) {
            val named = VERSIONED.matchEntire(image.fileName.toString())
            if (named != null && Version.parse(named.groupValues[2]) != null) image.resolveSibling(named.groupValues[1]) else image
        } else {
            userHome.resolve(".local/opt/nop")
        }
        if (home != image && Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS) && Files.exists(home.resolve(Installation.BUILT_FROM))) {
            return Located.Nowhere("$home holds a build from a checkout, which a release must not replace")
        }
        return Located.At(Place(image, home, installation.version, system = !Files.isWritable(parent)))
    }

    /**
     * Where a macOS install keeps its versions: under the user's Library, whatever bundle it runs
     * from. A bundle outside there is the one the user installed; one of the versions there was
     * started by such a bundle, which [rememberInstalled] noted.
     */
    private fun locateBundle(installation: Installation.Release, userHome: Path): Located {
        val real = runCatching { installation.launcher.toRealPath() }.getOrElse { installation.launcher.toAbsolutePath().normalize() }
        val bundle = real.parent?.takeIf { it.fileName?.toString() == "MacOS" }?.parent?.parent
        if (bundle == null || !Updater.isBundle(bundle)) return Located.Nowhere("nop's launcher is not in an app bundle")
        val home = userHome.resolve(MAC_HOME)
        val installed = if (bundle.parent?.let { same(it, home.parent) } == true) installedBundle(home) else bundle
        return Located.At(Place(bundle, home, installation.version, system = false, installed = installed))
    }

    /** The bundle [rememberInstalled] noted beside [home], if it is still a bundle. */
    private fun installedBundle(home: Path): Path? = runCatching {
        Path.of(Files.readString(Updater.sibling(home, INSTALLED)).trim())
    }.getOrNull()?.takeIf { Updater.isBundle(it) && Files.isDirectory(it) }

    /** Notes, beside the home, the bundle the user installed, for the versions it starts to copy themselves over. */
    internal fun rememberInstalled(place: Place) = runCatching {
        val bundle = place.installed?.takeIf { same(it, place.image) } ?: return@runCatching
        Files.createDirectories(place.home.parent)
        Files.writeString(Updater.sibling(place.home, INSTALLED), "$bundle\n")
    }

    /**
     * A copy of a checkout's build installed where launchers look (`installLocalCopy` in
     * build.gradle.kts), which the user may move onto releases instead. Null for any other nop: a
     * release, or a build run from inside its checkout, which nothing installs.
     */
    internal fun switchable(launcher: Path?, version: Version?): Place? {
        launcher ?: return null
        version ?: return null
        if (Installation.installedFrom(launcher) == null || Installation.checkoutAbove(launcher) != null) return null
        val real = runCatching { launcher.toRealPath() }.getOrElse { launcher.toAbsolutePath().normalize() }
        val image = real.parent?.parent ?: return null
        if (image.parent?.let(Files::isWritable) != true) return null
        return Place(image, image, version, system = false)
    }

    /** Whether this nop is such a build: see [switchable]. */
    val canSwitch: Boolean by lazy { switchable(Restart.launcher(), BuildInfo.version) != null }

    /** Whether this nop updates itself from releases at all. */
    val updatable: Boolean get() = located is Located.At

    /** The release a switch staged, which the next restart starts. */
    @Volatile
    private var switching: Pair<Place, Updater.Image>? = null

    /**
     * Moves a checkout build installed where launchers look onto releases: stages the latest release
     * beside it, off the calling thread, and leaves it [Status.Ready] for the next restart, which
     * points the home at it and starts it ([switchTarget]). The build is kept as `nop.build`.
     */
    fun switchToReleases() {
        val place = switchable(Restart.launcher(), BuildInfo.version) ?: return
        executor.execute { switchToReleases(place, updater) }
    }

    internal fun switchToReleases(place: Place, updater: Updater) {
        status = Status.Checking
        status = runCatching {
            val latest = updater.latest()
            Log.info("update: downloading ${latest.version} to switch ${place.home} from a build to releases")
            val staged = updater.stage(place.home, latest, listOf(place.image)) { done, total ->
                status = Status.Downloading(latest.version, done, total)
            }
            if (!carries(staged)) {
                throw UpdateException(
                    "${staged.version} cannot take over running terminals: quit nop and run " +
                        "scripts/install-release.sh --replace-build instead",
                )
            }
            switching = place to staged
            Status.Ready(staged.version, atRestart = true)
        }.getOrElse { failure ->
            val reason = if (RuntimeFiles.replaced()) RUNTIME_REPLACED else (failure as? UpdateException)?.message ?: failure.toString()
            Log.warn("update: $reason")
            Status.Failed(reason)
        }
    }

    /** Starts the checks. Called once, by the nop that owns the windows. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        automatic = Settings.loadAutoUpdate()
        val place = when (val at = located) {
            is Located.Nowhere -> {
                status = Status.Off(at.reason)
                return
            }
            is Located.At -> at.place
        }
        rememberInstalled(place)
        // Off the calling thread, which has windows to open: it asks the journal how the version died.
        executor.execute { noteFailedStarts(place, updater)?.let { rolledBack = it } }
        if (!automatic) {
            status = Status.Disabled
            return
        }
        schedule(place)
    }

    /** Turns the checks on or off, and remembers it. Off throws away an update staged but not started. */
    fun changeAutomatic(on: Boolean) {
        Settings.saveAutoUpdate(on)
        automatic = on
        val place = (located as? Located.At)?.place ?: return
        if (on) {
            status = Status.Idle
            schedule(place)
            checkNow()
        } else {
            synchronized(this) {
                scheduled?.cancel(false)
                scheduled = null
            }
            executor.execute { runCatching { discardStaged(place, updater) } }
            status = Status.Disabled
        }
    }

    /** Checks now, off the calling thread, for a release install. */
    fun checkNow() {
        val place = (located as? Located.At)?.place ?: return
        executor.execute { check(place, updater) }
    }

    private fun schedule(place: Place) = synchronized(this) {
        if (scheduled == null) {
            scheduled = executor.scheduleWithFixedDelay({ check(place, updater) }, FIRST_CHECK_MINUTES, CHECK_EVERY_HOURS * 60, TimeUnit.MINUTES)
        }
    }

    internal fun check(place: Place, updater: Updater) {
        if (RuntimeFiles.replaced()) {
            status = Status.Failed(RUNTIME_REPLACED)
            return
        }
        status = Status.Checking
        status = runCatching {
            val latest = updater.latest()
            val images = updater.images(place.home)
            // Staged and never started, but newer than any release there is now: a release taken back,
            // which is no longer something to install.
            val withdrawn = images.filter { it.version > latest.version && !it.tried && !it.failed }.map { it.dir }.toSet()
            if (withdrawn.isNotEmpty()) updater.prune(place.home, images.map { it.dir }.toSet() - withdrawn)
            if (latest.version <= place.version) return@runCatching Status.Current
            images.firstOrNull { it.version == latest.version && it.failed }?.let { failed ->
                val why = failed.failure ?: "no cause was recorded"
                return@runCatching Status.Failed("${latest.version} did not start here before ($why), so nop stays on ${place.version}")
            }
            candidate(place, updater)?.takeIf { it.version >= latest.version }?.let {
                return@runCatching Status.Ready(it.version, carries(it) && it.launcherDeath == null, it.launcherDeath)
            }
            Log.info("update: downloading ${latest.version} to stage beside ${place.home}")
            val reuse = listOf(place.image) + images.filter { it.healthy && it.dir != place.image }.map { it.dir }
            val staged = updater.stage(place.home, latest, reuse) { done, total -> status = Status.Downloading(latest.version, done, total) }
            // An older version staged and never started is superseded by this one.
            updater.prune(place.home, keep(place, updater) + staged.dir)
            Log.info("update: ${staged.version} is staged at ${staged.dir}")
            Status.Ready(staged.version, carries(staged))
        }.getOrElse { failure ->
            val reason = when {
                RuntimeFiles.replaced() -> RUNTIME_REPLACED
                failure is UpdateException -> failure.message ?: failure.toString()
                else -> failure.toString()
            }
            Log.warn("update: $reason")
            Status.Failed(reason)
        }
    }

    /** What to say when [RuntimeFiles.replaced]: nothing that starts a program works until a restart. */
    internal const val RUNTIME_REPLACED =
        "nop's files were replaced while it runs, so it cannot start the programs an update needs. Restart nop, then check again"


    /**
     * The launcher a restart should exec instead of this nop's own: a newer version staged beside the
     * install, when its build takes over this nop's handover. Marks it tried. Null for none.
     */
    fun restartTarget(): Path? =
        (located as? Located.At)?.place?.let { restartTarget(it, updater) }
            ?: switching?.let { (place, image) -> switchTarget(place, image, updater) }

    /**
     * The release a switch staged, with the home pointed at it and the build moved aside as
     * `nop.build`. Done here, as the restart is about to exec it, rather than once the release is up:
     * a release from before switches existed would not take over a home holding a build itself, and
     * nothing of this nop's is loaded from its files after this.
     */
    internal fun switchTarget(place: Place, image: Updater.Image, updater: Updater): Path? = runCatching {
        val build = Updater.sibling(place.home, "build")
        Updater.deleteTree(build)
        updater.activate(place.home, image.dir, build)
        updater.mark(image.dir, Updater.TRIED, "from=$build\nfromVersion=${place.version}\n")
        Log.info("update: restarting into ${image.version}; ${place.home} now starts releases, and the build is $build")
        image.launcher
    }.onFailure { Log.error("update: could not switch ${place.home} to ${image.version}", it) }.getOrNull()

    internal fun restartTarget(place: Place, updater: Updater, handover: Boolean = Handover.supported): Path? {
        val image = runCatching { candidate(place, updater) }.getOrNull() ?: return null
        if (!carries(image, handover)) {
            Log.info(
                "update: ${image.version} starts at nop's next start, not this restart: its build adopts handover " +
                    "${image.adopts.sorted()}, and this nop writes ${Handover.VERSION}",
            )
            return null
        }
        if (handover && image.launcherDeath != null) {
            Log.info(
                "update: ${image.version} starts at nop's next start, not this restart, which has terminals to carry over: " +
                    "its launcher died the last time (${image.launcherDeath})",
            )
            return null
        }
        return runCatching { start(place, image, "restarting into", updater) }
            .onFailure { Log.error("update: could not start ${image.version}", it) }
            .getOrNull()
    }

    /**
     * The launcher a starting nop should exec in place of itself: a newer version staged beside the
     * install, or one already installed there that this older launcher does not know of. Null to
     * carry on. Only for a start with nothing running yet, since nothing is carried over. A version
     * whose launcher died before has to answer [probe] first, so that a launcher which still does not
     * work costs this start a moment and not the whole nop.
     */
    fun redirectAtStart(): Path? =
        (located as? Located.At)?.place?.let { redirectAtStart(it, updater, Settings.loadAutoUpdate()) }

    internal fun redirectAtStart(
        place: Place,
        updater: Updater,
        automatic: Boolean,
        probe: (Path) -> UpdateProbe.Outcome = UpdateProbe::run,
    ): Path? {
        val image = runCatching { candidate(place, updater) }.getOrNull() ?: return null
        if (!image.tried && !automatic) return null
        if (image.launcherDeath != null) {
            (probe(image.launcher) as? UpdateProbe.Outcome.Failed)?.let { outcome ->
                Log.warn("update: not starting ${image.version} yet: its launcher died before (${image.launcherDeath}), and tried again now ${outcome.why}")
                return null
            }
        }
        return runCatching { start(place, image, "starting", updater) }
            .onFailure { Log.error("update: could not start ${image.version}", it) }
            .getOrNull()
    }

    /**
     * Called as soon as nop's own code runs, to leave word that the launcher did its part: a version
     * that ends after this ended by its own doing. Only for one being started for the first time.
     */
    fun noteStarted() {
        (located as? Located.At)?.place?.let { noteStarted(it, updater) }
    }

    internal fun noteStarted(place: Place, updater: Updater) {
        runCatching {
            if (!Files.exists(place.image.resolve(Updater.TRIED)) || Files.exists(place.image.resolve(Updater.HEALTHY))) return
            updater.mark(place.image, Updater.STARTED)
        }.onFailure { Log.warn("update: could not note that ${place.version} started: $it") }
    }

    /**
     * Called once this nop has come up — its windows open, the terminals it was handed taken up.
     * When it is a version that was just started for the first time, the install's home moves to it,
     * the versions no longer needed are deleted, and a stand-in for a system install is put in the
     * desktop's menu.
     */
    fun markHealthy() {
        (located as? Located.At)?.place?.let { markHealthy(it, updater) }
    }

    internal fun markHealthy(place: Place, updater: Updater, applications: Path? = null) {
        runCatching {
            val own = updater.images(place.home).firstOrNull { same(it.dir, place.image) } ?: return
            if (own.healthy || !own.tried) return
            updater.mark(own.dir, Updater.HEALTHY)
            val from = updater.triedFrom(own.dir)
            updater.activate(place.home, own.dir, aside(place, from?.second, updater))
            updater.prune(place.home, keep(place, updater) + listOfNotNull(from?.first))
            if (place.system) {
                if (applications != null) DesktopEntry.write(place.home, applications) else DesktopEntry.write(place.home)
            }
            Log.info("update: ${own.version} came up; ${place.home} now starts it")
            place.installed?.takeIf { !same(it, own.dir) }?.let { bundle -> installOver(own, bundle, updater) }
        }.onFailure { Log.error("update: could not finish installing ${place.version}", it) }
    }

    /** Copies [own] over the bundle the user starts, or says why it could not. */
    private fun installOver(own: Updater.Image, bundle: Path, updater: Updater) {
        runCatching { updater.install(own.dir, bundle) }
            .onSuccess {
                installProblem = null
                Log.info("update: ${own.version} is copied over $bundle")
            }
            .onFailure { failure ->
                val why = (failure as? UpdateException)?.message ?: failure.message ?: failure.toString()
                installProblem = "nop could not replace $bundle with ${own.version} ($why), so starting it goes on to " +
                    "${own.version} at ${own.dir} instead. To let nop replace it next time, allow nop under System Settings › " +
                    "Privacy & Security › App Management"
                Log.warn("update: could not copy ${own.version} over $bundle: $why")
            }
    }

    /**
     * The newest version beside the install that is newer than this one and may be started. Never the
     * directory this nop runs from, and newer than both the version this build says it is and the
     * version its directory is named for: a start that went to a version must not come back from it.
     */
    private fun candidate(place: Place, updater: Updater): Updater.Image? {
        val images = updater.images(place.home)
        val own = images.firstOrNull { same(it.dir, place.image) }?.version?.let { maxOf(it, place.version) } ?: place.version
        return images
            .filter { !same(it.dir, place.image) && it.version > own && !it.failed && (!it.tried || it.healthy) }
            .maxByOrNull { it.version }
    }

    private fun start(place: Place, image: Updater.Image, doing: String, updater: Updater): Path {
        if (!image.tried) {
            // The pid is this one's, since an exec keeps it; it is what a crash is looked up by.
            updater.mark(
                image.dir, Updater.TRIED,
                "from=${place.image}\nfromVersion=${place.version}\n" +
                    if (Handover.supported) "pid=${ProcessHandle.current().pid()}\n" else "",
            )
        }
        Log.info("update: $doing ${image.version} in place of ${place.version}")
        return image.launcher
    }

    /**
     * Whether a restart may start [image]: where restarts carry the terminals over, only a build that
     * takes this one's handover. Elsewhere a restart ends them anyway, so any build may.
     */
    private fun carries(image: Updater.Image, handover: Boolean = Handover.supported): Boolean =
        !handover || Handover.VERSION in image.adopts

    /**
     * A version that was started and never came up — a start that is not that version is the old one
     * again, so it did not — is marked failed, with why, and not tried again. Unless it was the
     * launcher that died, before any of the version's own code ran: that is put back to staged, for
     * the next start from scratch ([redirectAtStart]).
     */
    internal fun noteFailedStarts(
        place: Place,
        updater: Updater,
        crash: (pid: Long?, exe: Path, sinceMillis: Long) -> CrashRecord? = CrashRecord::find,
    ): RolledBack? = runCatching {
        var failed: RolledBack? = null
        for (image in updater.images(place.home)) {
            if (!image.tried || image.healthy || image.failed || same(image.dir, place.image)) continue
            val died = updater.triedAs(image.dir)?.let { (at, pid) -> crash(pid, image.launcher, at) }
            // What the core shows outranks the marker: nop execs its launcher again early on, to move
            // itself to a cgroup of its own, and that launcher can be the one that dies.
            val inLauncher = died?.inLauncher ?: !image.started
            val reason = when {
                died != null -> died.describe()
                inLauncher -> "its launcher ended before any of nop ran, and left no core dump"
                else -> "it ended before its windows were up, and left no core dump"
            }
            if (inLauncher) updater.launcherDied(image.dir, reason) else updater.fail(image.dir, reason)
            failed = RolledBack(image.version, reason, retried = inLauncher)
            Log.warn(
                "update: ${image.version} was started and never came up: $reason. This is ${place.version} again, and ${image.version} is " +
                    if (inLauncher) "tried again when nop is next started from scratch" else "not tried again",
            )
        }
        failed
    }.getOrNull()

    /** Versions staged and never started are thrown away. */
    private fun discardStaged(place: Place, updater: Updater) {
        val unstarted = updater.images(place.home).filter { it.version > place.version && !it.tried && !it.failed }.map { it.dir }.toSet()
        if (unstarted.isEmpty()) return
        updater.prune(place.home, updater.images(place.home).map { it.dir }.toSet() - unstarted)
    }

    /**
     * What stays when versions are pruned: this one, the newest healthy one older than it (what going
     * back would mean), and anything newer, which may be staged or starting.
     */
    private fun keep(place: Place, updater: Updater): Set<Path> {
        val images = updater.images(place.home)
        val previous = images.filter { it.healthy && it.version < place.version }.maxByOrNull { it.version }
        return setOf(place.image) + listOfNotNull(previous?.dir) + images.filter { it.version > place.version }.map { it.dir }
    }

    /**
     * Where a home that is still a directory of its own goes when it becomes a link: beside it as the
     * version it holds, when that name is free.
     */
    private fun aside(place: Place, version: Version?, updater: Updater): Path {
        val named = version?.let { updater.imageDir(place.home, it) }
        if (named != null && !Files.exists(named, LinkOption.NOFOLLOW_LINKS)) return named
        val previous = Updater.sibling(place.home, "previous")
        if (Files.isDirectory(place.home, LinkOption.NOFOLLOW_LINKS)) Updater.deleteTree(previous)
        return previous
    }

    private fun same(a: Path, b: Path): Boolean =
        runCatching { Files.isSameFile(a, b) }.getOrElse { a.toAbsolutePath().normalize() == b.toAbsolutePath().normalize() }

    /** The home of a macOS install's versions, under the user's home: a link to the newest that came up. */
    internal const val MAC_HOME = "Library/Application Support/nop/nop.app"

    /** Beside a macOS home: the path of the bundle the user installed. */
    private const val INSTALLED = "installed"

    /** `nop-1.2.6`: a version of the home `nop`. */
    private val VERSIONED = Regex("""(.+)-(\d+\.\d+\.\d+)""")

    private const val FIRST_CHECK_MINUTES = 2L
    private const val CHECK_EVERY_HOURS = 1L
}
