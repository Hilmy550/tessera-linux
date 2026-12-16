// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.Context
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException

/**
 * Per-session VirGL server (virglrenderer + libepoxy, built by scripts/gpu/build-virgl.sh).
 * Runs on Android and forwards guest Mesa virpipe OpenGL calls over a Unix socket in the
 * session's shared X11 directory to Android's native OpenGL ES / EGL driver, enabling hardware
 * graphics on MediaTek/Mali, Exynos, Tensor, and Adreno GPUs that Turnip doesn't cover yet.
 */
object VirglServer {
    const val BINARY_NAME = "libvirgl-server.so"
    const val SOCKET_NAME = ".virgl_test"
    const val GUEST_SOCKET_PATH = "/tmp/.X11-unix/$SOCKET_NAME"
    private const val MAX_LOG_CHARS = 8192

    fun available(context: Context): Boolean =
        File(context.applicationInfo.nativeLibraryDir, BINARY_NAME).isFile

    fun available(paths: ContainerPaths): Boolean =
        File(paths.nativeLibDir, BINARY_NAME).isFile

    fun socketFile(paths: ContainerPaths, session: Session): File =
        File(paths.x11SocketDir(session), SOCKET_NAME)

    /**
     * Starts the VirGL server for [session] and waits until its Unix socket exists.
     * Uses default fork-per-client mode so each guest process gets an isolated GL context.
     */
    suspend fun start(paths: ContainerPaths, session: Session): Process {
        val binary = File(paths.nativeLibDir, BINARY_NAME)
        if (!binary.isFile) throw IOException("this build has no VirGL server; run scripts/gpu/build-virgl.sh")

        val dir = paths.x11SocketDir(session).apply {
            mkdirs()
            setReadable(true, false)
            setWritable(true, false)
            setExecutable(true, false)
        }
        val socket = File(dir, SOCKET_NAME)
        socket.delete()

        val log = StringBuilder()
        val logLock = Any()
        val proc = ProcessBuilder(
            binary.path,
            "--use-egl-surfaceless",
            "--use-gles",
            "--socket-path=${socket.path}",
        ).redirectErrorStream(true).apply {
            environment()["LD_LIBRARY_PATH"] = paths.nativeLibDir.path
        }.start()

        val logReader = Thread({
            proc.inputStream.use { input ->
                val bytes = ByteArray(1024)
                while (true) {
                    val count = try { input.read(bytes) } catch (_: IOException) { break }
                    if (count < 0) break
                    synchronized(logLock) {
                        log.append(String(bytes, 0, count, Charsets.UTF_8))
                        if (log.length > MAX_LOG_CHARS) log.delete(0, log.length - MAX_LOG_CHARS)
                    }
                }
            }
        }, "tessera-virgl-log-${session.id}").apply { isDaemon = true; start() }

        fun logTail(): String = synchronized(logLock) {
            log.toString().trim().lines().takeLast(3).joinToString(" / ")
        }

        // Wait for the socket file rather than doing a dummy connect(), which would fork a worker.
        repeat(100) {
            if (socket.exists()) {
                runCatching { android.system.Os.chmod(socket.path, "666".toInt(8)) }
                return proc
            }
            if (!proc.isAlive) {
                logReader.join(250)
                throw IOException("VirGL server exited (${proc.exitValue()}): ${logTail()}")
            }
            delay(50)
        }
        proc.destroy()
        logReader.join(250)
        throw IOException("VirGL server didn't create $socket within 5 s: ${logTail()}")
    }
}
