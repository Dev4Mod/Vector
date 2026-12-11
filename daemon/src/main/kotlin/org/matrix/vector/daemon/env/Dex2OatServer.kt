package org.matrix.vector.daemon.env

import android.net.LocalServerSocket
import android.os.Build
import android.os.FileObserver
import android.os.SELinux
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.Paths
import kotlinx.coroutines.launch
import org.matrix.vector.ipc.IManagerService
import org.matrix.vector.daemon.VectorDaemon

private const val TAG = "VectorDex2Oat"

// Wrapper states mirrored directly from the IManagerService AIDL contract.
val DEX2OAT_OK = IManagerService.DEX2OAT_OK
val DEX2OAT_MOUNT_FAILED = IManagerService.DEX2OAT_MOUNT_FAILED
val DEX2OAT_SEPOLICY_INCORRECT = IManagerService.DEX2OAT_SEPOLICY_INCORRECT
val DEX2OAT_SELINUX_PERMISSIVE = IManagerService.DEX2OAT_SELINUX_PERMISSIVE
val DEX2OAT_CRASHED = IManagerService.DEX2OAT_CRASHED

object Dex2OatServer {
  private const val WRAPPER32 = "bin/dex2oat32"
  private const val WRAPPER64 = "bin/dex2oat64"
  private const val HOOKER32 = "bin/liboat_hook32.so"
  private const val HOOKER64 = "bin/liboat_hook64.so"

  private val dex2oatArray = arrayOfNulls<String>(6)
  private val fdArray = arrayOfNulls<FileDescriptor>(6)

  @Volatile
  var compatibility = DEX2OAT_OK
    private set

  private external fun doMountNative(
      enabled: Boolean,
      r32: String?,
      d32: String?,
      r64: String?,
      d64: String?
  )

  private external fun setSockCreateContext(context: String?): Boolean

  private external fun getSockPath(): String

  /** The nodes whose writes mean the SELinux state this daemon depends on may have moved. */
  private val SELINUX_NODES = listOf("/sys/fs/selinux/enforce", "/sys/fs/selinux/policy")

  /**
   * Watches [SELINUX_NODES] on every release this daemon runs on.
   *
   * `FileObserver(List<File>, int)` is API 29 and the minimum here is 27, where the only
   * constructors are the single-path ones -- deprecated in 29 precisely because they were replaced
   * by these. So below 29 this is one observer per node, and `stopWatching` has to reach all of
   * them, which is why the two live behind an object rather than being a `FileObserver` itself.
   */
  private object SelinuxObserver {
    private val observers: List<FileObserver> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          listOf(
              object : FileObserver(SELINUX_NODES.map(::File), FileObserver.CLOSE_WRITE) {
                override fun onEvent(event: Int, path: String?) = onSelinuxEvent()
              })
        } else {
          SELINUX_NODES.map { node ->
            @Suppress("DEPRECATION")
            object : FileObserver(node, FileObserver.CLOSE_WRITE) {
              override fun onEvent(event: Int, path: String?) = onSelinuxEvent()
            }
          }
        }

    fun startWatching() = observers.forEach(FileObserver::startWatching)

    fun stopWatching() = observers.forEach(FileObserver::stopWatching)
  }

  private fun onSelinuxEvent() {
    synchronized(this) {
      if (released) return
      if (compatibility == DEX2OAT_CRASHED) {
        SelinuxObserver.stopWatching()
        return
      }

      val enforcing =
          runCatching {
                Files.newInputStream(Paths.get("/sys/fs/selinux/enforce")).use {
                  it.read() == '1'.code
                }
              }
              .getOrDefault(false)

      when {
        !enforcing -> {
          if (compatibility == DEX2OAT_OK) doMount(false)
          compatibility = DEX2OAT_SELINUX_PERMISSIVE
        }
        hasSePolicyErrors() -> {
          if (compatibility == DEX2OAT_OK) doMount(false)
          compatibility = DEX2OAT_SEPOLICY_INCORRECT
        }
        compatibility != DEX2OAT_OK -> {
          doMount(true)
          if (notMounted()) {
            doMount(false)
            compatibility = DEX2OAT_MOUNT_FAILED
            SelinuxObserver.stopWatching()
          } else {
            compatibility = DEX2OAT_OK
          }
        }
      }
    }
  }

  /** Where ART keeps its compilers: Android 10 vs 11+ path differences. */
  private val compilerPaths: List<String> =
      if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
        listOf("dex2oat", "dex2oatd", "dex2oat64", "dex2oatd64").map {
          "/apex/com.android.runtime/bin/$it"
        }
      } else {
        listOf("dex2oat32", "dex2oatd32", "dex2oat64", "dex2oatd64").map {
          "/apex/com.android.art/bin/$it"
        }
      }

  /** Set once the wrappers were taken down for good, so that no SELinux event mounts them again. */
  private var released = false

  init {
    // Our mounts are made in init's namespace and outlive the daemon that made them. One started
    // later in the same boot would open the wrapper it left behind as the stock compiler, and hand
    // the wrapper itself out to be executed, endlessly.
    val stale = wrappedCompilers().orEmpty()
    if (stale.isEmpty()) {
      compilerPaths.forEach { checkAndAddDex2Oat(it) }
    } else {
      Log.w(TAG, "An earlier daemon left its wrapper over $stale")
      unmountWrappers()
      val left = wrappedCompilers().orEmpty()
      if (left.isNotEmpty()) Log.e(TAG, "Could not uncover $left")
      // Our own namespace was copied from init's with those mounts in it, and where /apex is
      // private taking them down there does not take them down here. Only init's view is clean.
      (compilerPaths - left.toSet()).forEach { checkAndAddDex2Oat(it, "/proc/1/root") }
    }

    openDex2oat(4, "/data/adb/modules/zygisk_vector/bin/liboat_hook32.so")
    openDex2oat(5, "/data/adb/modules/zygisk_vector/bin/liboat_hook64.so")
  }

  private fun hasSePolicyErrors(): Boolean {
    return SELinux.checkSELinuxAccess(
        "u:r:untrusted_app:s0", "u:object_r:dex2oat_exec:s0", "file", "execute") ||
        SELinux.checkSELinuxAccess(
            "u:r:untrusted_app:s0", "u:object_r:dex2oat_exec:s0", "file", "execute_no_trans")
  }

  private fun openDex2oat(id: Int, path: String) {
    runCatching {
      fdArray[id] = Os.open(path, OsConstants.O_RDONLY, 0)
      dex2oatArray[id] = path
    }
  }

  /**
   * The compiler paths covered by a wrapper of ours in init's namespace, once per mount, or null
   * if that could not be told.
   *
   * Recognised by what the mount is a bind of rather than by inode: after an update, the wrapper
   * still mounted is the previous build's, a file that no longer exists anywhere else.
   */
  private fun wrappedCompilers(): List<String>? =
      runCatching {
            File("/proc/1/mountinfo").readLines().mapNotNull { line ->
              // ID, parent ID, device, root within the filesystem, mount point, ...
              val fields = line.split(' ')
              fields.getOrNull(4)?.takeIf {
                it in compilerPaths && "/zygisk_vector/bin/dex2oat" in fields[3]
              }
            }
          }
          .onFailure { Log.e(TAG, "Failed to read init's mounts", it) }
          .getOrNull()

  /** Takes down every wrapper mount, whichever daemon made it. Whether none is left. */
  private fun unmountWrappers(): Boolean {
    // One call takes four paths, which is one layer of them all; mounts can be stacked.
    repeat(4) {
      val wrapped = wrappedCompilers() ?: return false
      if (wrapped.isEmpty()) return true
      doMountNative(
          false,
          wrapped.getOrNull(0),
          wrapped.getOrNull(1),
          wrapped.getOrNull(2),
          wrapped.getOrNull(3))
    }
    return wrappedCompilers()?.isEmpty() == true
  }

  /**
   * Gives ART its own compiler back before this daemon exits for another to take its place.
   *
   * Returns false, with the wrappers as they were, if they could not all be taken down.
   */
  fun release(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
    synchronized(this) {
      released = true
      if (unmountWrappers()) return true
      Log.e(TAG, "Could not take the dex2oat wrappers down")
      if (compatibility == DEX2OAT_OK && notMounted()) doMount(true)
      released = false
      return false
    }
  }

  private fun checkAndAddDex2Oat(path: String, root: String = "") {
    val file = File(root + path)
    if (!file.exists()) return

    runCatching {
          FileInputStream(file).use { fis ->
            val header = ByteArray(5)
            if (fis.read(header) != 5) return
            // Verify ELF Magic: 0x7F 'E' 'L' 'F'
            if (header[0] != 0x7F.toByte() ||
                header[1] != 'E'.code.toByte() ||
                header[2] != 'L'.code.toByte() ||
                header[3] != 'F'.code.toByte())
                return

            val is32Bit = header[4] == 1.toByte()
            val is64Bit = header[4] == 2.toByte()
            val isDebug = path.contains("dex2oatd")

            val index =
                when {
                  is32Bit -> if (isDebug) 1 else 0
                  is64Bit -> if (isDebug) 3 else 2
                  else -> -1
                }

            if (index != -1 && dex2oatArray[index] == null) {
              dex2oatArray[index] = path
              fdArray[index] = Os.open(file.path, OsConstants.O_RDONLY, 0)
              Log.i(TAG, "Detected $path -> Assigned Index $index")
            }
          }
        }
        .onFailure { dex2oatArray[dex2oatArray.indexOf(path)] = null }
  }

  private fun notMounted(): Boolean {
    for (i in 0 until 4) {
      val bin = dex2oatArray[i] ?: continue
      try {
        val apex = Os.stat("/proc/1/root$bin")
        val wrapper = Os.stat(if (i < 2) WRAPPER32 else WRAPPER64)
        if (apex.st_dev != wrapper.st_dev || apex.st_ino != wrapper.st_ino) {
          return true
        }
      } catch (e: ErrnoException) {
        return true
      }
    }
    return false
  }

  private fun doMount(enabled: Boolean) {
    doMountNative(enabled, dex2oatArray[0], dex2oatArray[1], dex2oatArray[2], dex2oatArray[3])
  }

  fun start() {
    if (notMounted()) {
      doMount(true)
      if (notMounted()) {
        doMount(false)
        compatibility = DEX2OAT_MOUNT_FAILED
        return
      }
    }

    SelinuxObserver.startWatching()
    onSelinuxEvent()

    // Run the socket accept loop in an IO coroutine
    VectorDaemon.scope.launch { runSocketLoop() }
  }

  private fun runSocketLoop() {
    Log.i(TAG, "Dex2oat wrapper daemon start")
    val sockPath = getSockPath()
    Log.d(TAG, "wrapper path: $sockPath")

    val xposedFile = "u:object_r:xposed_file:s0"
    val dex2oatExec = "u:object_r:dex2oat_exec:s0"

    if (SELinux.checkSELinuxAccess("u:r:dex2oat:s0", dex2oatExec, "file", "execute_no_trans")) {
      SELinux.setFileContext(WRAPPER32, dex2oatExec)
      SELinux.setFileContext(WRAPPER64, dex2oatExec)
      setSockCreateContext("u:r:dex2oat:s0")
    } else {
      SELinux.setFileContext(WRAPPER32, xposedFile)
      SELinux.setFileContext(WRAPPER64, xposedFile)
      setSockCreateContext("u:r:installd:s0")
    }
    SELinux.setFileContext(HOOKER32, xposedFile)
    SELinux.setFileContext(HOOKER64, xposedFile)

    runCatching {
          // Closed by hand rather than with `use`: LocalServerSocket only implements Closeable
          // from API 28, and this daemon runs from 27. The client socket below has implemented it
          // since 17, so that one keeps `use`.
          val server = LocalServerSocket(sockPath)
          try {
            setSockCreateContext(null)
            while (true) {
              // This blocks until the C++ wrapper connects
              server.accept().use { client ->
                val input = client.inputStream
                val output = client.outputStream
                val id = input.read()
                if (id in fdArray.indices && fdArray[id] != null) {
                  client.setFileDescriptorsForSend(arrayOf(fdArray[id]!!))
                  output.write(1)
                }
              }
            }
          } finally {
            server.close()
          }
        }
        .onFailure {
          Log.e(TAG, "Dex2oat wrapper daemon crashed", it)
          if (compatibility == DEX2OAT_OK) {
            doMount(false)
            compatibility = DEX2OAT_CRASHED
          }
        }
  }
}
