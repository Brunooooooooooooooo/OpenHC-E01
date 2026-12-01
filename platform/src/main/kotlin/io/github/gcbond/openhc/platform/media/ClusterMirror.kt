package io.github.gcbond.openhc.platform.media

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 把解码器的画面同时画到两块窗口（中控、仪表）的 GL 线程：解码器输出到一张 [SurfaceTexture]，这里每来一帧就把它
 * 拷到挂着的中控窗口和仪表窗口，不解两遍、不回读。
 *
 * 和 DiPlay-Geely-E01 的 FlyTextureMirror（GPL-3.0，提交 473fdc8，本类照它改写）的区别：
 * DiPlay 只在飞屏那一段开镜像，靠手机每 2 秒一个关键帧把解码器换到纹理上；HiCar 没法请求关键帧，E01（安卓 5.1）
 * 上解码器换 Surface 就得重建、等下一个关键帧，所以这里改成**整个投屏会话一直开着**（设置里打开「仪表飞屏」才用），
 * 中控 / 仪表两块窗口随时挂上、摘下，解码器从头到尾对着同一张纹理，飞屏时中控画面不断。
 *
 * 用法（界面线程）：
 * - [start] 建好纹理，拿到的 Surface 交给解码器（[VideoDecoder.setSurface]）；
 * - [attachCenter] / [detachCenter]：中控 SurfaceView 的 Surface 来了、没了；
 * - [attachCluster] / [detachCluster]：仪表窗口（Presentation）的 Surface；
 * - [setFrameSize]：画面尺寸定下来时给一次；
 * - [close]：解码器先不画了再关。
 * 所有 GL 操作都在本类自己的线程上；回调（[Listener]）也在那个线程上，界面要自己切回主线程。
 */
class ClusterMirror(private val log: (String) -> Unit) {

    interface Listener {
        /** 仪表窗口真的画出第一帧了（合成器收下了）。 */
        fun onClusterFrame()

        /** 某一块窗口连着几帧画不上去，已经摘掉：[slot] 是 [SLOT_CENTER] 或 [SLOT_CLUSTER]。 */
        fun onWindowBroken(slot: Int)
    }

    private class Window(val surface: EGLSurface, var width: Int, var height: Int, var failures: Int = 0)

    private val thread = object : HandlerThread("OpenHC-ClusterMirror", Process.THREAD_PRIORITY_DISPLAY) {}

    init {
        // 线程要起来 Looper 才有。之前没起线程就拿 Looper 建 Handler，在这台车（安卓 5.1）上直接抛异常、被吞成
        // 「GL 镜像建不起来」——12-01 实车每次投屏都退回直出、「仪表」按钮永远说「还没进入投屏」，根子就在这一行没写。
        thread.start()
    }

    private val handler by lazy { Handler(thread.looper) }

    @Volatile
    private var listener: Listener? = null

    @Volatile
    private var closing = false

    // ---------- 以下全在 GL 线程上
    private var display: EGLDisplay? = null
    private var config: EGLConfig? = null
    private var context: EGLContext? = null

    /** 没有窗口挂着时让它成为当前面，好把帧消费掉、把解码器的输出缓冲还回去。 */
    private var pbuffer: EGLSurface? = null
    private var current: EGLSurface? = null
    private val windows = arrayOf<Window?>(null, null)
    private var textureId = 0
    private var program = 0
    private var positionAttr = -1
    private var texCoordAttr = -1
    private var texMatrixUniform = -1
    private var samplerUniform = -1
    private var surfaceTexture: SurfaceTexture? = null
    private var textureSurface: Surface? = null
    private var clusterFrameShown = false
    private var framePending = false

    /** 画面宽高之比；0 表示还不知道。 */
    private var frameAspect = 0f
    private var lastSlowLogMs = 0L
    private val texMatrix = FloatArray(16)

    private val quadPositions: FloatBuffer = directFloats(
        floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f),
    )
    private val quadTexCoords: FloatBuffer = directFloats(
        floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f),
    )

    /**
     * 起线程、建 EGL 和纹理，返回给解码器用的 Surface；建不起来返回 null（调用方退回解码器直接出 SurfaceView 的路，
     * 并调 [close]）。界面线程调用，会等 GL 线程建完（一般一两百毫秒，最多等 [START_WAIT_MILLIS]）。
     */
    fun start(width: Int, height: Int, listener: Listener): Surface? {
        this.listener = listener
        val latch = CountDownLatch(1)
        var result: Surface? = null
        val posted = runCatching {
            handler.post {
                result = try {
                    openGl(width, height)
                } catch (thrown: Throwable) {
                    log("fly.display mirror failed ${thrown.javaClass.simpleName}")
                    releaseGl()
                    null
                }
                latch.countDown()
            }
            true
        }.getOrDefault(false)
        if (posted) runCatching { latch.await(START_WAIT_MILLIS, TimeUnit.MILLISECONDS) }
        return result
    }

    /** 中控 SurfaceView 的 Surface 来了。界面线程调用，不等。 */
    fun attachCenter(surface: Surface) {
        handler.post { attachOnGl(SLOT_CENTER, surface) }
    }

    /** 中控的 Surface 要没了：先调这个，再让 SurfaceView 把它销毁。不等。 */
    fun detachCenter() {
        handler.post { detachOnGl(SLOT_CENTER) }
    }

    /** 仪表窗口的 Surface 来了。界面线程调用，不等。 */
    fun attachCluster(surface: Surface) {
        handler.post { attachOnGl(SLOT_CLUSTER, surface) }
    }

    /** 仪表窗口要收了：等 GL 线程把那块窗口拆掉再返回（最多 [DETACH_WAIT_MILLIS]），之后才可以关 Presentation。 */
    fun detachCluster() {
        val latch = CountDownLatch(1)
        val posted = runCatching {
            handler.post {
                detachOnGl(SLOT_CLUSTER)
                latch.countDown()
            }
            true
        }.getOrDefault(false)
        if (posted) runCatching { latch.await(DETACH_WAIT_MILLIS, TimeUnit.MILLISECONDS) }
    }

    /** 画面尺寸（解码器给的）：纹理的缓冲大小、以及画到窗口上时按它留边，免得被拉扁。 */
    fun setFrameSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        handler.post {
            surfaceTexture?.setDefaultBufferSize(width, height)
            frameAspect = width.toFloat() / height
        }
    }

    /** 解码器已经不往纹理上画了再调；会等 GL 线程收完（最多 [CLOSE_WAIT_MILLIS]）。之后本对象作废。 */
    fun close() {
        closing = true
        val latch = CountDownLatch(1)
        val posted = runCatching {
            handler.post {
                try {
                    releaseGl()
                } catch (thrown: Throwable) {
                    log("fly.display close failed ${thrown.javaClass.simpleName}")
                }
                latch.countDown()
            }
            true
        }.getOrDefault(false)
        if (posted) runCatching { latch.await(CLOSE_WAIT_MILLIS, TimeUnit.MILLISECONDS) }
        thread.quitSafely()
    }

    // ---------------------------------------------------------------- GL 线程

    private fun openGl(width: Int, height: Int): Surface? {
        val eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return fail("egl")
        display = eglDisplay
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return fail("egl")
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attributes, 0, configs, 0, 1, configCount, 0) ||
            configCount[0] <= 0
        ) {
            return fail("egl")
        }
        val chosen = configs[0] ?: return fail("egl")
        config = chosen
        val contextAttributes = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val eglContext = EGL14.eglCreateContext(eglDisplay, chosen, EGL14.EGL_NO_CONTEXT, contextAttributes, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) return fail("egl")
        context = eglContext
        val pixelBuffer = EGL14.eglCreatePbufferSurface(
            eglDisplay,
            chosen,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
            0,
        )
        if (pixelBuffer == EGL14.EGL_NO_SURFACE) return fail("egl")
        pbuffer = pixelBuffer
        if (!makeCurrent(pixelBuffer)) return fail("egl")
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        if (!buildProgram()) return fail("egl")
        val texture = SurfaceTexture(textureId)
        if (width > 0 && height > 0) {
            texture.setDefaultBufferSize(width, height)
            frameAspect = width.toFloat() / height
        }
        texture.setOnFrameAvailableListener({ onFrameAvailable() }, handler)
        surfaceTexture = texture
        val surface = Surface(texture)
        textureSurface = surface
        log("fly.display mirror")
        return surface
    }

    private fun attachOnGl(slot: Int, surface: Surface) {
        if (closing) return
        val eglDisplay = display ?: return
        val chosen = config ?: return
        detachOnGl(slot)
        if (!surface.isValid) {
            log("fly.display window invalid slot=$slot")
            return
        }
        val window = EGL14.eglCreateWindowSurface(
            eglDisplay,
            chosen,
            surface,
            intArrayOf(EGL14.EGL_NONE),
            0,
        )
        if (window == EGL14.EGL_NO_SURFACE) {
            log("fly.display window failed slot=$slot")
            listener?.onWindowBroken(slot)
            return
        }
        val size = windowSize(eglDisplay, window)
        windows[slot] = Window(window, size[0], size[1])
        if (slot == SLOT_CLUSTER) clusterFrameShown = false
        // 手里已经有解码器的最新一帧：先画上去，新窗口不用等到下一帧。
        if (surfaceTexture != null) drawFrame()
    }

    private fun detachOnGl(slot: Int) {
        val eglDisplay = display ?: return
        val window = windows[slot] ?: return
        windows[slot] = null
        // 这块窗口可能正被当成当前面，先挪到像素缓冲上再拆。
        pbuffer?.let { EGL14.eglMakeCurrent(eglDisplay, it, it, context) }
        EGL14.eglDestroySurface(eglDisplay, window.surface)
        current = null
    }

    private fun onFrameAvailable() {
        if (closing) return
        // 合并：上一帧还没画就又来一帧时只画最新的一张。
        if (framePending) return
        framePending = true
        handler.post { drawFrame() }
    }

    private fun drawFrame() {
        framePending = false
        val eglDisplay = display ?: return
        val texture = surfaceTexture ?: return
        val idle = pbuffer ?: return
        val startedNs = System.nanoTime()
        // 帧一定要消费掉：不消费的话解码器的输出缓冲回不去，中控也跟着停。一块窗口都没有时画到像素缓冲上丢掉。
        val first = windows[SLOT_CENTER] ?: windows[SLOT_CLUSTER]
        if (first == null || !makeCurrent(first.surface)) {
            if (!makeCurrent(idle)) return
        }
        texture.updateTexImage()
        texture.getTransformMatrix(texMatrix)
        for (slot in intArrayOf(SLOT_CENTER, SLOT_CLUSTER)) {
            val window = windows[slot] ?: continue
            if (!makeCurrent(window.surface)) {
                broken(slot)
                continue
            }
            draw(window.width, window.height)
            if (EGL14.eglSwapBuffers(eglDisplay, window.surface)) {
                window.failures = 0
                if (slot == SLOT_CLUSTER && !clusterFrameShown) {
                    clusterFrameShown = true
                    log("fly.display frame")
                    listener?.onClusterFrame()
                }
            } else if (++window.failures >= MAX_FRAME_FAILURES) {
                // 连着几帧都换不上去：这块窗口已经没了，不是这一帧的问题。
                broken(slot)
            }
        }
        val spentMs = (System.nanoTime() - startedNs) / 1_000_000L
        if (spentMs > SLOW_MS) {
            val nowMs = System.nanoTime() / 1_000_000L
            if (lastSlowLogMs == 0L || nowMs - lastSlowLogMs >= SLOW_LOG_GAP_MS) {
                lastSlowLogMs = nowMs
                log("fly.display paint slow $spentMs")
            }
        }
    }

    private fun broken(slot: Int) {
        val window = windows[slot] ?: return
        windows[slot] = null
        pbuffer?.let { EGL14.eglMakeCurrent(display, it, it, context) }
        EGL14.eglDestroySurface(display, window.surface)
        current = null
        log("fly.display window lost ${if (slot == SLOT_CENTER) "centre" else "cluster"}")
        listener?.onWindowBroken(slot)
    }

    private fun makeCurrent(surface: EGLSurface): Boolean {
        if (current === surface) return true
        val ok = EGL14.eglMakeCurrent(display, surface, surface, context)
        current = if (ok) surface else null
        return ok
    }

    private fun draw(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        // 知道画面比例时按比例居中、四周留黑边（仪表窗口是整块屏，和画面比例不一定一样）；不知道就铺满。
        val windowAspect = width.toFloat() / height
        val viewportWidth: Int
        val viewportHeight: Int
        if (frameAspect > 0f && windowAspect > 0f && frameAspect != windowAspect) {
            if (windowAspect > frameAspect) {
                viewportHeight = height
                viewportWidth = (height * frameAspect).toInt().coerceAtLeast(1)
            } else {
                viewportWidth = width
                viewportHeight = (width / frameAspect).toInt().coerceAtLeast(1)
            }
        } else {
            viewportWidth = width
            viewportHeight = height
        }
        GLES20.glViewport((width - viewportWidth) / 2, (height - viewportHeight) / 2, viewportWidth, viewportHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        quadPositions.position(0)
        GLES20.glEnableVertexAttribArray(positionAttr)
        GLES20.glVertexAttribPointer(positionAttr, 2, GLES20.GL_FLOAT, false, 0, quadPositions)
        quadTexCoords.position(0)
        GLES20.glEnableVertexAttribArray(texCoordAttr)
        GLES20.glVertexAttribPointer(texCoordAttr, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)
        GLES20.glUniformMatrix4fv(texMatrixUniform, 1, false, texMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(samplerUniform, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(positionAttr)
        GLES20.glDisableVertexAttribArray(texCoordAttr)
    }

    private fun buildProgram(): Boolean {
        val vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vertex == 0 || fragment == 0) {
            if (vertex != 0) GLES20.glDeleteShader(vertex)
            if (fragment != 0) GLES20.glDeleteShader(fragment)
            return false
        }
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, vertex)
        GLES20.glAttachShader(id, fragment)
        GLES20.glLinkProgram(id)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            GLES20.glDeleteProgram(id)
            return false
        }
        program = id
        positionAttr = GLES20.glGetAttribLocation(id, "aPosition")
        texCoordAttr = GLES20.glGetAttribLocation(id, "aTextureCoord")
        texMatrixUniform = GLES20.glGetUniformLocation(id, "uTexMatrix")
        samplerUniform = GLES20.glGetUniformLocation(id, "sTexture")
        return positionAttr >= 0 && texCoordAttr >= 0 &&
            texMatrixUniform >= 0 && samplerUniform >= 0
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun windowSize(eglDisplay: EGLDisplay, window: EGLSurface): IntArray {
        val width = IntArray(1)
        val height = IntArray(1)
        EGL14.eglQuerySurface(eglDisplay, window, EGL14.EGL_WIDTH, width, 0)
        EGL14.eglQuerySurface(eglDisplay, window, EGL14.EGL_HEIGHT, height, 0)
        return intArrayOf(width[0], height[0])
    }

    private fun fail(reason: String): Surface? {
        log("fly.display mirror failed $reason")
        releaseGl()
        return null
    }

    /** 拆掉 [openGl] 建的一切。建到一半来调也行，调两次也行。 */
    private fun releaseGl() {
        val eglDisplay = display
        val eglContext = context
        if (eglDisplay != null) {
            val pixelBuffer = pbuffer
            // 着色器和纹理属于 context：context 还是当前的时候删。
            val glReady = eglContext != null && pixelBuffer != null &&
                EGL14.eglMakeCurrent(eglDisplay, pixelBuffer, pixelBuffer, eglContext)
            if (glReady) {
                if (program != 0) GLES20.glDeleteProgram(program)
                if (textureId != 0) GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            }
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            for (slot in windows.indices) {
                windows[slot]?.let { EGL14.eglDestroySurface(eglDisplay, it.surface) }
                windows[slot] = null
            }
            if (pixelBuffer != null) EGL14.eglDestroySurface(eglDisplay, pixelBuffer)
            pbuffer = null
            current = null
            if (eglContext != null) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        program = 0
        textureId = 0
        context = null
        display = null
        config = null
        textureSurface?.release()
        textureSurface = null
        surfaceTexture?.release()
        surfaceTexture = null
        listener = null
    }

    companion object {
        const val SLOT_CENTER = 0
        const val SLOT_CLUSTER = 1
        private const val SLOW_MS = 32L
        private const val SLOW_LOG_GAP_MS = 5_000L
        private const val START_WAIT_MILLIS = 3_000L
        private const val DETACH_WAIT_MILLIS = 1_000L
        private const val CLOSE_WAIT_MILLIS = 2_000L
        private const val MAX_FRAME_FAILURES = 3

        private fun directFloats(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(values)
                    position(0)
                }

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = aPosition;
                vTextureCoord = (uTexMatrix * aTextureCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
        """
    }
}
