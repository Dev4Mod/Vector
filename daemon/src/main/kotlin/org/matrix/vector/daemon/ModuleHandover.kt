package org.matrix.vector.daemon

import android.os.SystemClock
import android.system.Os
import android.util.Log
import java.io.File
import kotlin.concurrent.thread
import org.matrix.vector.daemon.env.Dex2OatServer
import org.matrix.vector.daemon.ipc.SystemServerService

private const val TAG = "VectorHandover"
private const val WATCH_INTERVAL_MS = 100L
private const val WATCH_LIMIT_MS = 5 * 60 * 1000L

/**
 * Lets a daemon that outlived a soft reboot step aside for the build now installed on disk.
 *
 * The daemon is started once per boot by `service.sh` and holds `/data/adb/lspd/lock`, so a soft
 * reboot leaves it running: a replayed `service.sh` stands down on the lock, and the survivor
 * re-injects into the next system_server. That is right while the module is unchanged, and wrong
 * after it was replaced in place: the new zygote loads the new Zygisk library, while this process
 * keeps serving the framework dex it read into memory at start, so the two halves of one framework
 * come from different builds and nothing between them checks.
 *
 * The check runs when system_server dies, before the daemon claims the rendezvous name again, and
 * keeps running until the next system_server has come for it: `ksud soft-reboot` stops the
 * framework first and swaps a staged update in afterwards. The Zygisk side waits up to ten seconds
 * for the rendezvous, which the new daemon claims long before then.
 */
object ModuleHandover {
  /**
   * The files whose replacement means a different build, relative to the module directory.
   *
   * `module.prop` is deliberately not one of them. KernelSU copies it into the live module as soon
   * as an update is staged, so that its manager can show the new version, while every other file
   * waits in `modules_update` for the next boot. A version read from it would send a soft reboot
   * after any staged update into a hand-over to the very build that is already running.
   */
  private val buildFiles = listOf("daemon.apk", "framework/vector.dex")

  /**
   * The module directory, taken as a path while it certainly is the one we were started from.
   *
   * `service.sh` starts the daemon from inside it, but the working directory is an inode: a root
   * manager that installs an update by swapping the directory leaves it pointing at the deleted
   * one, where every relative read still finds the old build. Only the path finds the new one.
   */
  @Volatile private var moduleDir: String? = null

  /** [identify] of [buildFiles] as they were when this daemon started. */
  @Volatile private var startedFrom: List<String>? = null

  @Volatile private var watcher: Thread? = null
  @Volatile private var watchDeadline = 0L

  fun recordModuleDir() {
    val dir = runCatching { File(".").canonicalPath }.getOrNull() ?: return
    // A daemon started from /data/local/tmp/daemon.apk is a debug build pushed by hand, which has
    // no relation to the module's files and must not be replaced by them.
    val classPath = System.getProperty("java.class.path") ?: return
    if (runCatching { File(classPath).canonicalPath }.getOrNull() != File(dir, "daemon.apk").path)
        return
    moduleDir = dir
    startedFrom = identify(dir)
  }

  /**
   * Each build file as its inode, size and modification time, or as missing.
   *
   * Contents are not hashed: the installer patches a random string into `daemon.apk` on every
   * install, so even the same build installed twice is two different files, which is what a
   * replacement is anyway. An identity also costs one `stat` per file on a path that runs while
   * the framework is down.
   */
  private fun identify(dir: String): List<String> =
      buildFiles.map { name ->
        runCatching { Os.stat("$dir/$name").run { "$st_dev:$st_ino:$st_size:$st_mtime" } }
            .getOrDefault("missing")
      }

  /** Whether the module's files were replaced since this daemon started. */
  fun isSuperseded(): Boolean {
    val dir = moduleDir ?: return false
    val before = startedFrom ?: return false
    val now = identify(dir)
    // A file gone missing is a module halfway through being replaced, or being removed; neither
    // leaves a build to hand over to.
    if (now == before || "missing" in now) return false
    // The root manager will not start a daemon from a module in this state, and neither should we.
    if (File(dir, "disable").exists() || File(dir, "remove").exists()) return false
    Log.w(TAG, "Module files in $dir were replaced since this daemon started")
    return true
  }

  /** Hands over if the module is replaced before the next system_server attaches. */
  fun watchUntilAttached() {
    if (moduleDir == null) return
    watchDeadline = SystemClock.elapsedRealtime() + WATCH_LIMIT_MS
    if (watcher?.isAlive == true) return
    watcher =
        thread(name = "handover", isDaemon = true) {
          runCatching { Os.seteuid(0) } // per thread; see handOver
          while (!SystemServerService.systemServerRequested &&
              SystemClock.elapsedRealtime() < watchDeadline) {
            if (isSuperseded()) {
              handOver()
              break
            }
            Thread.sleep(WATCH_INTERVAL_MS)
          }
        }
  }

  /**
   * Starts the installed build's daemon and exits this one.
   *
   * The new daemon is only launched once this process is gone, because it would otherwise find the
   * lock held and stand down, which is exactly what keeps us alive across soft reboots. Exiting
   * runs the shutdown hook that releases the lock.
   *
   * The launcher re-enters init's mount namespace before running `service.sh`: this process lives
   * in a private one carrying the resource-cache shadow, and a daemon unshared from in here would
   * inherit it on top of its own. The dex2oat wrappers are mounted in init's, so they have to be
   * taken down by [Dex2OatServer.release] instead.
   *
   * Must run with euid 0, as binder threads do: the main thread drops to 1000 after injecting.
   *
   * Returns only if the launcher could not be started or the wrappers not taken down, in which
   * case the caller carries on as before: exiting would leave the device without any daemon, or
   * with one compiling through the wrapper, and an outdated one is the lesser harm.
   */
  @Synchronized
  fun handOver() {
    val dir = moduleDir ?: return
    val pid = Os.getpid()
    val launcher =
        "while [ -d /proc/$pid ]; do sleep 0.1; done; " +
            "exec /system/bin/nsenter -t 1 -m /system/bin/sh '$dir/service.sh'"
    Log.w(TAG, "Handing over to the installed build")
    val successor =
        runCatching {
              val devNull = File("/dev/null")
              ProcessBuilder("/system/bin/sh", "-c", launcher)
                  .redirectInput(devNull)
                  .redirectOutput(devNull)
                  .redirectError(devNull)
                  .start()
            }
            .onFailure { Log.e(TAG, "Could not start the installed build's daemon; staying", it) }
            .getOrNull() ?: return
    if (!Dex2OatServer.release()) {
      successor.destroy()
      return
    }
    kotlin.system.exitProcess(0)
  }
}
