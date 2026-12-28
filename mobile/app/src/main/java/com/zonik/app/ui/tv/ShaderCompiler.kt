package com.zonik.app.ui.tv

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import com.zonik.app.data.DebugLog

/**
 * Compiles the effects' shaders on a thread of its own, in a GL context that shares its objects
 * with the renderer's.
 *
 * There are about 150 of them, and the first time a TV sees a version of one its driver compiles
 * it from source: well over half a minute for the lot on a Chromecast. Done before the first
 * frame, as it used to be, that was a black screen and a frozen app after every update (the
 * driver keeps the results, so later starts were quick). Here the picture starts as soon as the
 * effect it needs is ready and the rest follow in the background.
 *
 * Made on the GL thread, from the renderer's current context. [next] gives what to compile next, or
 * null when there is nothing for now; it and what it gives run on this thread. The thread then
 * waits for [wake], since a world's smaller shader (LeanShader) is only asked for once it is on.
 */
internal class ShaderCompiler(private val next: () -> (() -> Unit)?) {
    @Volatile private var stopped = false
    private val work = java.util.concurrent.Semaphore(0)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE

    /** False when the device will not give a second context: compile on the GL thread instead. */
    fun start(): Boolean {
        display = EGL14.eglGetCurrentDisplay()
        val mine = EGL14.eglGetCurrentContext()
        val id = IntArray(1)
        EGL14.eglQueryContext(display, mine, EGL14.EGL_CONFIG_ID, id, 0)
        // The same config when it can back an offscreen surface, else any that can.
        val config = choose(intArrayOf(EGL14.EGL_CONFIG_ID, id[0], EGL14.EGL_NONE)) { surfaceTypes(it) and EGL14.EGL_PBUFFER_BIT != 0 }
            ?: choose(
                intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE,
                ),
            ) { true }
            ?: return false
        context = EGL14.eglCreateContext(display, config, mine, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        if (context == EGL14.EGL_NO_CONTEXT) return false
        surface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        if (surface == EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(display, context)
            return false
        }
        Thread(::run, "ShaderCompiler").start()
        return true
    }

    fun stop() {
        stopped = true
        work.release()
    }

    /** There is something new to compile. */
    fun wake() { if (work.availablePermits() == 0) work.release() }

    private fun run() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        val started = System.currentTimeMillis()
        var n = 0
        var told = false
        if (EGL14.eglMakeCurrent(display, surface, surface, context)) {
            while (!stopped) {
                val job = next()
                if (job == null) {
                    if (!told) DebugLog.d("ShaderCompiler", "$n shaders ready in ${System.currentTimeMillis() - started} ms")
                    told = true
                    work.acquire()
                    continue
                }
                job()
                n++
            }
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        } else {
            DebugLog.w("ShaderCompiler", "Could not use the second context: ${EGL14.eglGetError()}")
        }
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
    }

    private fun choose(attributes: IntArray, ok: (EGLConfig) -> Boolean): EGLConfig? {
        val out = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attributes, 0, out, 0, 1, n, 0) || n[0] < 1) return null
        return out[0]?.takeIf(ok)
    }

    private fun surfaceTypes(c: EGLConfig): Int {
        val v = IntArray(1)
        EGL14.eglGetConfigAttrib(display, c, EGL14.EGL_SURFACE_TYPE, v, 0)
        return v[0]
    }
}
