// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import java.io.File

/** Which hardware graphics path a GUI session uses. */
enum class GpuBackend(val label: String) {
    NONE("Software"),
    TURNIP("Turnip + Zink"),
    VIRGL("VirGL"),
}

/** User preference for which GPU backend to use when more than one is available. */
enum class GpuPreference(val label: String) {
    AUTO("Auto"),
    TURNIP("Turnip"),
    VIRGL("VirGL"),
}

/**
 * Hardware graphics for GUI apps:
 * - [GpuBackend.TURNIP] on supported Adreno phones: our own Mesa build (scripts/gpu/build-mesa.sh)
 *   with Turnip, Mesa's Vulkan driver, talking to Android's GPU device (/dev/kgsl-3d0), and Zink
 *   giving OpenGL on top of it.
 * - [GpuBackend.VIRGL] on MediaTek/Mali, Exynos, Tensor, and unsupported Adreno GPUs: Android-side
 *   virglrenderer ([VirglServer]) talking to Android's native OpenGL ES / EGL driver, paired with
 *   guest Mesa's `virpipe` driver over a Unix socket in `/tmp/.X11-unix/.virgl_test`.
 */
object GpuDriver {
    const val GUEST_DIR = "/opt/tessera-gpu"
    /** Adreno's GPU device; world-readable and writable, so apps need no group for it. */
    const val KGSL = "/dev/kgsl-3d0"
    private const val TAG = "GpuDriver"

    /**
     * What makes apps use Turnip + Zink. Frames reach the X server as plain images: Termux:X11's DRI3
     * hangs Mesa (see LIBGL_DRI3_DISABLE), so GLX goes through Zink's Kopper "DRI2" path and
     * Vulkan presents in software ("sw"), without SysV shared memory, which Android doesn't
     * have ("noshm": with it, presenting dies of SIGBUS). Checked on an Adreno 740: glxgears
     * at ~240 fps, Firefox and HandBrake (GTK 4, EGL) drawing. Turnip's own options come from
     * the app's [GpuFix]es; see [env].
     */
    private val ENV = mapOf(
        "LD_LIBRARY_PATH" to "$GUEST_DIR/lib",
        "__GLX_VENDOR_LIBRARY_NAME" to "mesa",
        "__EGL_VENDOR_LIBRARY_FILENAMES" to "$GUEST_DIR/share/glvnd/egl_vendor.d/50_mesa.json",
        "VK_ICD_FILENAMES" to "$GUEST_DIR/share/vulkan/icd.d/freedreno_icd.aarch64.json",
        "LIBGL_DRIVERS_PATH" to "$GUEST_DIR/lib/dri",
        "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
        "GALLIUM_DRIVER" to "zink",
        "MESA_VK_WSI_DEBUG" to "sw,noshm",
        "LIBGL_KOPPER_DRI2" to "1",
    )

    /** What makes an app use Turnip + Zink, with [fixes] for its drawing bugs. */
    fun env(fixes: Set<GpuFix>): Map<String, String> =
        ENV + ("TU_DEBUG" to (listOf("noconform") + fixes.map { it.tuDebug }).joinToString(","))

    /** What makes an app use VirGL (guest Mesa virpipe talking to [VirglServer]). */
    fun virglEnv(): Map<String, String> = mapOf(
        "GALLIUM_DRIVER" to "virpipe",
        "VTEST_SOCKET_NAME" to VirglServer.GUEST_SOCKET_PATH,
    )

    /** Environment for the chosen [backend]. */
    fun env(backend: GpuBackend, fixes: Set<GpuFix> = emptySet()): Map<String, String> = when (backend) {
        GpuBackend.TURNIP -> env(fixes)
        GpuBackend.VIRGL -> virglEnv()
        GpuBackend.NONE -> emptyMap()
    }

    private val bundle = OptBundle(GUEST_DIR, "gpu/mesa-turnip.tgz", "gpu/VERSION", TAG)

    /**
     * Whether this build carries the Turnip driver and the phone has an Adreno GPU the app can
     * open, of a model Turnip knows.
     */
    fun turnipAvailable(context: Context): Boolean =
        File(KGSL).canRead() && bundle.available(context) && supports(renderer(context))

    /** Whether this build carries the VirGL server for Android OpenGL ES acceleration. */
    fun virglAvailable(context: Context): Boolean = VirglServer.available(context)

    /** Whether this build and phone can use hardware graphics (Turnip or VirGL). */
    fun available(context: Context): Boolean =
        turnipAvailable(context) || virglAvailable(context)

    fun availableBackends(context: Context): List<GpuBackend> = buildList {
        if (turnipAvailable(context)) add(GpuBackend.TURNIP)
        if (virglAvailable(context)) add(GpuBackend.VIRGL)
    }

    fun resolveBackend(turnipReady: Boolean, virglReady: Boolean, preference: GpuPreference): GpuBackend =
        when (preference) {
            GpuPreference.AUTO -> when {
                turnipReady -> GpuBackend.TURNIP
                virglReady -> GpuBackend.VIRGL
                else -> GpuBackend.NONE
            }
            GpuPreference.TURNIP -> if (turnipReady) GpuBackend.TURNIP else if (virglReady) GpuBackend.VIRGL else GpuBackend.NONE
            GpuPreference.VIRGL -> if (virglReady) GpuBackend.VIRGL else if (turnipReady) GpuBackend.TURNIP else GpuBackend.NONE
        }

    fun activeBackend(context: Context, preference: GpuPreference = GpuPreference.AUTO): GpuBackend =
        resolveBackend(turnipAvailable(context), virglAvailable(context), preference)

    /**
     * The Adreno models with 700 and 800 numbers that the bundled Mesa's Turnip has (Mesa 26.2:
     * src/freedreno/common/freedreno_devices.py); others in those series are newer than it.
     * Older series are left alone: Turnip has nearly all of them, under names that don't always
     * match Android's (Android's 662 is Mesa's 644).
     */
    private val TURNIP_7XX_8XX = setOf(702, 704, 725, 730, 735, 740, 750, 810, 829, 830, 840)

    /** Whether Turnip drives the GPU Android names [renderer] ("Adreno (TM) 740"); true when unknown. */
    internal fun supports(renderer: String?): Boolean {
        val model = renderer?.let { Regex("""Adreno\D{0,8}?(\d{3})(?!\d)""").find(it) }?.groupValues?.get(1)?.toInt() ?: return true
        return model !in 700..899 || model in TURNIP_7XX_8XX
    }

    /** What the diagnostics say about the GPU. */
    fun describe(context: Context): String {
        val name = renderer(context)
        val backends = availableBackends(context)
        val gpuName = when {
            name != null -> name
            File(KGSL).canRead() -> "Adreno, model unknown"
            else -> "GPU unknown"
        }
        val notes = buildList {
            if (File(KGSL).canRead() && name != null && !supports(name)) {
                add("Turnip doesn't support this model yet")
            }
            if (backends.isEmpty()) add("no hardware driver in this build")
            else add("available: ${backends.joinToString { it.label }}")
        }
        return "$gpuName (${notes.joinToString("; ")})"
    }

    @Volatile private var cachedRenderer: String? = null

    /**
     * The GPU's name, from Android's OpenGL ES ("Adreno (TM) 710"), or null if it can't be read.
     * Asked once per system build: it takes an EGL context.
     */
    fun renderer(context: Context): String? {
        cachedRenderer?.let { return it.ifEmpty { null } }
        val prefs = context.getSharedPreferences(TAG, Context.MODE_PRIVATE)
        val key = "renderer:${android.os.Build.FINGERPRINT}"
        val name = prefs.getString(key, null) ?: (probeRenderer() ?: "").also { prefs.edit().putString(key, it).apply() }
        cachedRenderer = name
        return name.ifEmpty { null }
    }

    /** On a thread of its own, so no context current on the caller's (Termux:X11's) is touched. */
    private fun probeRenderer(): String? {
        var name: String? = null
        val t = Thread({ name = runCatching(::eglRenderer).onFailure { android.util.Log.w(TAG, "reading the GPU's name", it) }.getOrNull() }, "gpu-probe")
        t.start()
        t.join(5000)
        return name
    }

    private fun eglRenderer(): String? {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) return null
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attrs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) || count[0] == 0) return null
        val config = configs[0] ?: return null
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        if (context == EGL14.EGL_NO_CONTEXT) return null
        val surface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        try {
            if (surface == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, surface, surface, context)) return null
            return GLES20.glGetString(GLES20.GL_RENDERER)
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            // Not eglTerminate: the display is the whole process's, and Termux:X11 draws with it.
        }
    }

    /** Whether Turnip's driver is unpacked in [rootfs], ready to use. */
    fun installed(context: Context, rootfs: File): Boolean = turnipAvailable(context) && bundle.installed(context, rootfs)

    /** Whether [backend] can run in PRoot [rootfs]. */
    fun installed(context: Context, rootfs: File, backend: GpuBackend): Boolean = when (backend) {
        GpuBackend.TURNIP -> installed(context, rootfs)
        GpuBackend.VIRGL -> virglAvailable(context)
        GpuBackend.NONE -> false
    }

    /** Unpacks Turnip's driver into [rootfs]; see [OptBundle.install]. */
    fun install(context: Context, rootfs: File): Boolean = bundle.install(context, rootfs)

    /** Whether Turnip's driver is in the chroot system; known once [installAsRoot] ran. */
    fun installedAsRoot(context: Context): Boolean = turnipAvailable(context) && bundle.installedAsRoot(context)

    /** Whether [backend] can run in a root-backed container. */
    fun installedAsRoot(context: Context, backend: GpuBackend): Boolean = when (backend) {
        GpuBackend.TURNIP -> installedAsRoot(context)
        GpuBackend.VIRGL -> virglAvailable(context)
        GpuBackend.NONE -> false
    }

    /** Unpacks Turnip's driver into the chroot system; see [OptBundle.installAsRoot]. */
    fun installAsRoot(context: Context, rootfs: File, su: String): Boolean = bundle.installAsRoot(context, rootfs, su)
}

/**
 * Workarounds for drawing bugs in the driver, chosen per app from its Graphics fixes menu. Each
 * is a Turnip option (TU_DEBUG); [default] ones are on until the user turns them off.
 */
enum class GpuFix(val tuDebug: String, val default: Boolean) {
    /**
     * UBWC, Adreno's framebuffer compression, off. With it, some frames of Chromium-based apps
     * (VS Code) reach the window with only every sixth 16x16 block drawn, the rest black, until
     * the next frame. Costs memory bandwidth.
     */
    NO_COMPRESSION("noubwc", true),

    /** Draws straight to memory instead of in tiles (GMEM), for parts drawn wrong or missing. */
    DIRECT_RENDERING("sysmem", false),

    /** Flushes caches and waits after every draw, for flicker and half-drawn frames. Slow. */
    SYNC_DRAWS("flushall,syncdraw", false),
}
