package com.frederic22.hyperextreme.hook.alivedynamic

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.view.Surface
import com.frederic22.hyperextreme.hook.HookRuntime
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import kotlin.math.max

/**
 * Flyme 9 动态视频壁纸渲染场景（阶段 1B-1 MVP：401 浪流，1080×2340 60fps 全 I 帧 H.264）。
 *
 * 严格硬解回收策略：
 * * `setVisible(false)`（灭屏/AOD、MC 音乐锁屏让路、切换或关闭）立即 `stop()` + `release()` 硬件 `MediaCodec`，
 *   同时保留 `SurfaceTexture` 上已锁存的末帧（无首次硬解帧前保留 PNG 缩略图），确保零黑屏、零硬解实例泄漏；
 * * `setVisible(true)`（唤醒/恢复可见）在现有 `Surface` 上异步重建 `MediaCodec` 并从原源时钟无缝续播；
 * * `close()` 在 GL 线程严格销毁 `MediaCodec`、`MediaExtractor`、`Surface`、`SurfaceTexture`、OES 纹理、缩略图纹理、VAO/VBO 与着色器。
 */
internal class FlymeVideoScene(
    assets: AssetManager,
    variant: Int,
    dark: Boolean,
    private val width: Int,
    private val height: Int,
    continuous: Boolean,
    private val glHandler: Handler,
    private val invalidate: () -> Unit,
) : AliveDynamicScene {

    private companion object {
        const val BASE = "flyme-video/"
        const val TAG = "ALIVE_DYN_VIDEO"
    }

    private val motion: FlymeVideoMotion
    private val texture = IntArray(1)
    private val thumbnail = IntArray(1)
    private val vao = IntArray(2)
    private val vbo = IntArray(1)
    private val projection = FloatArray(16)
    private val transform = FloatArray(16)
    private val thumbnailTransform = FloatArray(16)

    private var shader: AliveDynamicGl? = null
    private var thumbnailShader: AliveDynamicGl? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var decoder: FlymeVideoDecoder? = null

    @Volatile private var frameAvailable = false
    private var hasFrame = false
    private var closed = false
    private var visible = false

    init {
        if (width < 1 || height < 1) throw IOException("Invalid video viewport")
        val index = variant - 400
        if (index !in 1..3) throw IOException("Unknown Flyme video variant: $variant")
        val loopEndUs = when (index) {
            1 -> 9_983_333L
            2 -> 8_000_000L
            else -> 9_950_000L
        }
        val slug = when (index) {
            1 -> "langliu"
            2 -> "shenqian"
            else -> "lianyi"
        }
        motion = FlymeVideoMotion(loopEndUs).apply { setContinuous(continuous) }

        try {
            val s = AliveDynamicGl(assets, "${BASE}video_vertex.glsl", "${BASE}video_runtime_frag.glsl")
            val ts = AliveDynamicGl(assets, "${BASE}video_vertex.glsl", "${BASE}thumbnail_runtime_frag.glsl")
            shader = s
            thumbnailShader = ts

            // 首帧就绪前先展示 PNG 缩略图，杜绝黑屏
            assets.open("${ADYN_ASSET_ROOT}${BASE}$slug.png").use { input ->
                val bmp = BitmapFactory.decodeStream(input) ?: throw IOException("Invalid video thumbnail: $slug")
                try {
                    GLES30.glGenTextures(1, thumbnail, 0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, thumbnail[0])
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                    GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
                } finally {
                    bmp.recycle()
                }
            }

            GLES30.glGenTextures(1, texture, 0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture[0])
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            val st = SurfaceTexture(texture[0]).apply {
                setDefaultBufferSize(1080, 2340)
                setOnFrameAvailableListener({
                    if (!closed) {
                        frameAvailable = true
                        invalidate()
                    }
                }, glHandler)
            }
            surfaceTexture = st
            val surf = Surface(st)
            surface = surf
            decoder = FlymeVideoDecoder(
                assets = assets,
                assetPath = "${ADYN_ASSET_ROOT}${BASE}mz_video_wallpaper_v${index}_1080.mp4",
                surface = surf,
                handler = glHandler,
                invalidate = invalidate,
            )

            val quad = floatArrayOf(
                -1f, 1f, 0f, 0f, 1f,
                1f, 1f, 0f, 1f, 1f,
                1f, -1f, 0f, 1f, 0f,
                -1f, 1f, 0f, 0f, 1f,
                1f, -1f, 0f, 1f, 0f,
                -1f, -1f, 0f, 0f, 0f,
            )
            val vertBuf = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            vertBuf.put(quad).flip()
            GLES30.glGenVertexArrays(2, vao, 0)
            GLES30.glGenBuffers(1, vbo, 0)
            GLES30.glBindVertexArray(vao[0])
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, vertBuf, GLES30.GL_STATIC_DRAW)
            bindAttr(s, "a_position", 3, 0)
            bindAttr(s, "a_texCoord0", 2, 12)

            GLES30.glBindVertexArray(vao[1])
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[0])
            bindAttr(ts, "a_position", 3, 0)
            bindAttr(ts, "a_texCoord0", 2, 12)

            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

            Matrix.setIdentityM(projection, 0)
            Matrix.setIdentityM(transform, 0)
            Matrix.setIdentityM(thumbnailTransform, 0)
            thumbnailTransform[5] = -1f
            thumbnailTransform[13] = 1f
            if (width >= height) {
                projection[5] = (width * width.toDouble() / height).toInt() / height.toFloat()
            }

            s.use()
            s.matrix("u_projectionViewMatrix", projection)
            s.f("u_dark_strength", if (dark) 1f else 0f)
            GLES30.glUniform1i(s.at("u_texture"), 0)

            ts.use()
            ts.matrix("u_projectionViewMatrix", projection)
            ts.f("u_dark_strength", if (dark) 1f else 0f)
            GLES30.glUniform1i(ts.at("u_texture"), 0)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun bindAttr(p: AliveDynamicGl, name: String, size: Int, offset: Int) {
        val loc = GLES30.glGetAttribLocation(p.id, name)
        if (loc < 0) throw IOException("Missing video attribute: $name")
        GLES30.glEnableVertexAttribArray(loc)
        GLES30.glVertexAttribPointer(loc, size, GLES30.GL_FLOAT, false, 20, offset)
    }

    override fun change(scene: Int, animate: Boolean) {
        if (scene == 0) {
            setVisible(false)
        } else {
            motion.interaction()
        }
    }

    override fun setVisible(visible: Boolean) {
        if (closed || this.visible == visible) return
        this.visible = visible
        motion.setVisible(visible)
        runCatching { decoder?.setVisible(visible) }.onFailure {
            HookRuntime.log("$TAG 切换硬解可见态失败（visible=$visible）：${it.message}")
        }
    }

    override fun setContinuous(continuous: Boolean) {
        motion.setContinuous(continuous)
    }

    override fun advance(nowNanos: Long, continuous: Boolean) {
        motion.setContinuous(continuous)
        motion.advance(nowNanos)
        if (visible && motion.takeTick()) {
            runCatching { decoder?.request(motion.sourceTimeUs()) }.onFailure {
                HookRuntime.log("$TAG 请求视频帧异常：${it.message}")
            }
        }
    }

    override fun active(continuous: Boolean): Boolean =
        frameAvailable || motion.active()

    override fun isTransitioning(): Boolean = false

    override fun render() {
        if (closed) return
        val st = surfaceTexture
        if (frameAvailable && st != null) {
            frameAvailable = false
            runCatching {
                st.updateTexImage()
                st.getTransformMatrix(transform)
                hasFrame = true
                // 拿到首个硬解帧后即可释放缩略图纹理与着色器
                thumbnailShader?.let {
                    it.close()
                    thumbnailShader = null
                }
                if (thumbnail[0] != 0) {
                    GLES30.glDeleteTextures(1, thumbnail, 0)
                    thumbnail[0] = 0
                }
            }
        }

        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        val currentShader = if (hasFrame) shader else thumbnailShader
        if (currentShader != null) {
            currentShader.use()
            currentShader.matrix("u_transform_matrix", if (hasFrame) transform else thumbnailTransform)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(
                if (hasFrame) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES30.GL_TEXTURE_2D,
                if (hasFrame) texture[0] else thumbnail[0],
            )
            GLES30.glBindVertexArray(vao[if (hasFrame) 0 else 1])
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6)
        }
        finalizeDynamicOpaqueAlpha()
    }

    override fun close() {
        if (closed) return
        closed = true
        visible = false
        decoder?.close(); decoder = null
        surface?.release(); surface = null
        surfaceTexture?.let {
            runCatching { it.setOnFrameAvailableListener(null) }
            runCatching { it.release() }
        }
        surfaceTexture = null
        shader?.close(); shader = null
        thumbnailShader?.close(); thumbnailShader = null
        GLES30.glDeleteBuffers(1, vbo, 0)
        GLES30.glDeleteVertexArrays(2, vao, 0)
        if (texture[0] != 0) {
            GLES30.glDeleteTextures(1, texture, 0)
            texture[0] = 0
        }
        if (thumbnail[0] != 0) {
            GLES30.glDeleteTextures(1, thumbnail, 0)
            thumbnail[0] = 0
        }
    }
}

/** Flyme 9 动态视频时钟：交互后全速 60fps 播 7s → 7~8s 减速 → 8s 停帧省电（支持持续流动）。 */
private class FlymeVideoMotion(private val loopEndUs: Long) {
    private companion object {
        const val NORMAL_NS = 7_000_000_000L
        const val END_NS = 8_000_000_000L
        const val SLOW_SPEED = 0.3333f
    }

    private var last = -1L
    private var activityStart = -1L
    private var nextTick = -1L
    private var sourceUs = 0.0
    private var speed = 1f
    private var visible = false
    private var continuous = true
    private var running = true
    private var tick = false

    fun setVisible(value: Boolean) {
        if (visible == value) return
        visible = value
        pause()
        if (value) interaction()
    }

    fun setContinuous(value: Boolean) {
        if (continuous == value) return
        continuous = value
        if (value) interaction()
    }

    fun interaction() {
        activityStart = -1L
        nextTick = -1L
        speed = 1f
        running = true
    }

    fun pause() {
        last = -1L
        nextTick = -1L
        tick = false
    }

    fun sourceTimeUs(): Long = sourceUs.toLong() % loopEndUs

    fun takeTick(): Boolean {
        val r = tick
        tick = false
        return r
    }

    fun active(): Boolean = visible && (continuous || running)

    fun advance(now: Long) {
        tick = false
        if (!visible) return
        if (activityStart < 0L) activityStart = now
        if (last >= 0L && now < last) {
            last = now
            nextTick = now
            return
        }
        last = now
        val age = max(0L, now - activityStart)
        if (!continuous && age >= END_NS) {
            speed = SLOW_SPEED
            running = false
            return
        }
        if (!running && !continuous) return
        speed = if (continuous || age <= NORMAL_NS) {
            1f
        } else {
            1f + (SLOW_SPEED - 1f) * (age - NORMAL_NS) / (END_NS - NORMAL_NS).toFloat()
        }
        val fps = (speed * 30f + 30f).toInt().coerceAtLeast(15)
        if (nextTick < 0L || now >= nextTick) {
            sourceUs = (sourceUs + 1_000_000.0 * speed / fps) % loopEndUs
            val interval = 1_000_000_000L / fps
            nextTick = if (nextTick < 0L) now + interval else max(nextTick + interval, now)
            tick = true
        }
    }
}

/** 全 I 帧异步硬件视频解码器：严格运行在 GL Handler 线程，不可见立即释放 MediaCodec。 */
private class FlymeVideoDecoder(
    assets: AssetManager,
    assetPath: String,
    private val surface: Surface,
    private val handler: Handler,
    private val invalidate: () -> Unit,
) : AutoCloseable {

    private companion object {
        const val TAG = "ALIVE_DYN_DECODER"
    }

    private val inputQueue = ArrayDeque<Int>()
    private val extractor = MediaExtractor()
    private val format: MediaFormat
    private var codec: MediaCodec? = null
    private var requestedUs = 0L
    private var lastQueuedUs = -1L
    private var frameIntervalUs = 16_666
    private var outstanding = 0
    private var recoveries = 0
    private var visible = false
    private var closed = false
    private var pending = true

    init {
        var found: MediaFormat? = null
        try {
            assets.openFd(assetPath).use { afd ->
                extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            for (track in 0 until extractor.trackCount) {
                val cand = extractor.getTrackFormat(track)
                val mime = cand.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("video/")) {
                    found = cand
                    extractor.selectTrack(track)
                    break
                }
            }
            format = found ?: throw IOException("No video track in $assetPath")
            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                frameIntervalUs = 1_000_000 / max(1, format.getInteger(MediaFormat.KEY_FRAME_RATE))
            }
        } catch (t: Throwable) {
            runCatching { extractor.release() }
            throw t
        }
    }

    fun setVisible(value: Boolean) {
        if (closed || visible == value) return
        visible = value
        if (value) {
            pending = true
            startCodec()
        } else {
            stopCodec()
        }
    }

    fun request(timeUs: Long) {
        if (closed || !visible) return
        requestedUs = max(0L, timeUs)
        pending = true
        feed()
    }

    private fun startCodec() {
        stopCodec()
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return
        val created = MediaCodec.createDecoderByType(mime)
        codec = created
        try {
            created.setCallback(
                object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(owner: MediaCodec, index: Int) {
                        if (owner !== codec || !visible || closed) return
                        inputQueue.addLast(index)
                        feedSafely()
                    }

                    override fun onOutputBufferAvailable(
                        owner: MediaCodec,
                        index: Int,
                        info: MediaCodec.BufferInfo,
                    ) {
                        if (owner !== codec || !visible || closed) return
                        runCatching {
                            outstanding = max(0, outstanding - 1)
                            val render = (info.flags and
                                (MediaCodec.BUFFER_FLAG_CODEC_CONFIG or MediaCodec.BUFFER_FLAG_END_OF_STREAM)) == 0
                            owner.releaseOutputBuffer(index, render)
                            feed()
                        }.onFailure {
                            HookRuntime.log("$TAG 释放输出帧异常：${it.message}")
                            stopCodec()
                        }
                    }

                    override fun onOutputFormatChanged(owner: MediaCodec, format: MediaFormat) = Unit

                    override fun onError(owner: MediaCodec, error: MediaCodec.CodecException) {
                        if (owner !== codec || closed) return
                        HookRuntime.log("$TAG MediaCodec 错误（第 ${recoveries + 1} 次）：${error.message}")
                        stopCodec()
                        if (visible && recoveries++ < 2) {
                            runCatching {
                                pending = true
                                startCodec()
                            }.onFailure {
                                HookRuntime.log("$TAG 重建硬解器失败：${it.message}")
                            }
                        }
                    }
                },
                handler,
            )
            created.configure(format, surface, null, 0)
            created.start()
            invalidate()
        } catch (t: Throwable) {
            stopCodec()
            throw t
        }
    }

    private fun feedSafely() {
        runCatching { feed() }.onFailure {
            HookRuntime.log("$TAG 喂帧异常：${it.message}")
            stopCodec()
        }
    }

    private fun feed() {
        val c = codec ?: return
        if (!visible || closed || !pending || inputQueue.isEmpty() || outstanding >= 2) return
        selectFrame(requestedUs)
        val sampleUs = extractor.sampleTime
        if (sampleUs < 0L) return
        pending = false
        if (sampleUs == lastQueuedUs) return
        val idx = inputQueue.removeFirst()
        val buf = c.getInputBuffer(idx) ?: return
        buf.clear()
        val size = extractor.readSampleData(buf, 0)
        if (size <= 0) return
        c.queueInputBuffer(idx, 0, size, sampleUs, 0)
        lastQueuedUs = sampleUs
        outstanding++
    }

    private fun selectFrame(timeUs: Long) {
        val current = extractor.sampleTime
        val delta = timeUs - current
        if (current < 0L || delta < 0L || delta > frameIntervalUs * 2.5) {
            extractor.seekTo(timeUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            return
        }
        if (delta > frameIntervalUs * 0.5 && !extractor.advance()) {
            extractor.seekTo(timeUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        }
        if (delta > frameIntervalUs * 1.5 && !extractor.advance()) {
            extractor.seekTo(timeUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        }
    }

    private fun stopCodec() {
        val old = codec
        codec = null
        inputQueue.clear()
        outstanding = 0
        lastQueuedUs = -1L
        if (old != null) {
            runCatching { old.stop() }
            runCatching { old.release() }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        visible = false
        stopCodec()
        runCatching { extractor.release() }
    }
}
