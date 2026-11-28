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
import android.os.HandlerThread
import android.view.Surface
import com.frederic22.hyperextreme.hook.HookRuntime
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * 全局共享单线程硬解队列：
 * 将旧视频场景的 `stop/release` 与新视频场景的 `MediaExtractor` 初始化 / `MediaCodec` 申请排入同一串行线程，
 * 杜绝快速切换 `401 / 402 / 403` 时新旧解码器并发争抢硬件槽位。
 */
private object FlymeCodecWorker {
    private val thread = HandlerThread("he-adyn-codec").apply {
        isDaemon = true
        start()
    }
    val handler: Handler = Handler(thread.looper)
}

/**
 * Flyme 9 动态视频壁纸渲染场景（401 浪流 / 402 深潜 / 403 涟漪，1080×2340 60fps 全 I 帧 H.264）。
 *
 * 异步硬解架构（阶段 1B-2 审查加固）：
 * * `MediaExtractor` 初始化、`MediaCodec` 的 `allocate/configure/start` 与 `stop/release` 全部运行在共享串行
 *   [FlymeCodecWorker] 线程上，带 `AtomicInteger generation` 取消守卫与资源不足有界重试，**彻底零阻塞 `he-adyn-gl` 线程**；
 * * 首帧硬解就绪前继续由 PNG 缩略图兜底，确保亮屏瞬间零黑屏；
 * * `close()` 将 `stopCodec → extractor.release → surface.release → surfaceTexture.release` 按严格顺序提交到共享解码线程。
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
            shader = s
            val ts = AliveDynamicGl(assets, "${BASE}video_vertex.glsl", "${BASE}thumbnail_runtime_frag.glsl")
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
                onFirstReady = { glHandler.post { if (!closed) invalidate() } },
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
        decoder?.setVisible(visible)
    }

    override fun setContinuous(continuous: Boolean) {
        motion.setContinuous(continuous)
    }

    override fun advance(nowNanos: Long, continuous: Boolean) {
        motion.setContinuous(continuous)
        motion.advance(nowNanos)
        if (visible && motion.takeTick()) {
            decoder?.request(motion.sourceTimeUs())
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
        val st = surfaceTexture
        surfaceTexture = null
        val surf = surface
        surface = null
        st?.let { runCatching { it.setOnFrameAvailableListener(null) } }

        val dec = decoder
        decoder = null
        if (dec != null) {
            // 按严格顺序在全局共享解码线程收尾：codec.stop/release → extractor.release → surface → surfaceTexture
            dec.closeAsync(surf, st)
        } else {
            surf?.let { runCatching { it.release() } }
            st?.let { runCatching { it.release() } }
        }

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

/**
 * 全局串行工作线程异步硬解器：
 * * 所有 `MediaExtractor`（openFd/setDataSource/选轨）与 `MediaCodec`（allocate/configure/start/stop/release）
 *   均运行在共享 [FlymeCodecWorker.handler]，保证旧实例完全释放后再申请新实例，且绝不阻塞 GL 线程；
 * * 通过 [generation] 代际号守卫合并/取消陈旧任务，并在硬件槽位紧张时做有界重试；
 * * `feed()` 在确认存在可用输入缓冲后先 `pending.getAndSet(false)` 领取请求再读取 `requestedUs`，避免丢弃末帧。
 */
private class FlymeVideoDecoder(
    private val assets: AssetManager,
    private val assetPath: String,
    private val surface: Surface,
    private val onFirstReady: () -> Unit,
) {
    private companion object {
        const val TAG = "ALIVE_DYN_DECODER"
        val START_RETRY_DELAYS_MS = longArrayOf(120L, 250L, 450L)
    }

    private val codecHandler: Handler = FlymeCodecWorker.handler

    private val generation = AtomicInteger(0)
    private val closed = AtomicBoolean(false)
    private val desiredVisible = AtomicBoolean(false)
    private val requestedUs = AtomicLong(0L)
    private val pending = AtomicBoolean(true)
    private val feedScheduled = AtomicBoolean(false)

    // 仅由 codecHandler 串行访问
    private val inputQueue = ArrayDeque<Int>()
    private var extractor: MediaExtractor? = null
    private var format: MediaFormat? = null
    private var codec: MediaCodec? = null
    private var retryTask: Runnable? = null
    private var lastQueuedUs = -1L
    private var frameIntervalUs = 16_666
    private var outstanding = 0
    private var recoveries = 0

    private val feedTask = Runnable {
        feedScheduled.set(false)
        feedSafely()
    }

    fun setVisible(value: Boolean) {
        if (closed.get()) return
        if (desiredVisible.getAndSet(value) == value) return
        val gen = generation.incrementAndGet()
        if (value) {
            pending.set(true)
            codecHandler.post {
                cancelRetryOnCodecThread()
                if (!isStartStillValid(gen)) return@post
                startCodecWithRetry(gen, attempt = 0)
            }
        } else {
            codecHandler.post {
                cancelRetryOnCodecThread()
                if (closed.get()) return@post
                if (!desiredVisible.get() || gen == generation.get()) {
                    stopCodec()
                }
            }
        }
    }

    fun request(timeUs: Long) {
        if (closed.get() || !desiredVisible.get()) return
        requestedUs.set(max(0L, timeUs))
        pending.set(true)
        scheduleFeed()
    }

    private fun scheduleFeed() {
        if (feedScheduled.compareAndSet(false, true)) {
            codecHandler.post(feedTask)
        }
    }

    private fun isStartStillValid(gen: Int): Boolean =
        !closed.get() && gen == generation.get() && desiredVisible.get()

    private fun cancelRetryOnCodecThread() {
        retryTask?.let { codecHandler.removeCallbacks(it) }
        retryTask = null
    }

    /** 在解码线程延迟创建并初始化 MediaExtractor；初始化前后核对代际，取消时立即释放。 */
    private fun ensureExtractorOnCodecThread(gen: Int): MediaFormat? {
        format?.let { return it }
        if (!isStartStillValid(gen)) return null
        val created = MediaExtractor()
        try {
            assets.openFd(assetPath).use { afd ->
                created.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            if (!isStartStillValid(gen)) {
                runCatching { created.release() }
                return null
            }
            var found: MediaFormat? = null
            for (track in 0 until created.trackCount) {
                val cand = created.getTrackFormat(track)
                val mime = cand.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("video/")) {
                    found = cand
                    created.selectTrack(track)
                    break
                }
            }
            if (found == null || !isStartStillValid(gen)) {
                runCatching { created.release() }
                if (found == null) throw IOException("No video track in $assetPath")
                return null
            }
            if (found.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                frameIntervalUs = 1_000_000 / max(1, found.getInteger(MediaFormat.KEY_FRAME_RATE))
            }
            extractor = created
            format = found
            return found
        } catch (t: Throwable) {
            runCatching { created.release() }
            throw t
        }
    }

    private fun startCodecWithRetry(gen: Int, attempt: Int) {
        if (!isStartStillValid(gen)) return
        runCatching {
            startCodec(gen)
        }.onFailure { err ->
            stopCodec()
            HookRuntime.log("$TAG 异步启动硬解失败（第 ${attempt + 1} 次）：${err.message}")
            if (isStartStillValid(gen) && attempt < START_RETRY_DELAYS_MS.size) {
                val delayMs = START_RETRY_DELAYS_MS[attempt]
                val task = Runnable {
                    retryTask = null
                    if (isStartStillValid(gen)) {
                        startCodecWithRetry(gen, attempt + 1)
                    }
                }
                cancelRetryOnCodecThread()
                retryTask = task
                codecHandler.postDelayed(task, delayMs)
            }
        }
    }

    private fun startCodec(gen: Int) {
        stopCodec()
        if (!isStartStillValid(gen)) return
        val fmt = ensureExtractorOnCodecThread(gen) ?: return
        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return
        val created = MediaCodec.createDecoderByType(mime)
        if (!isStartStillValid(gen)) {
            runCatching { created.release() }
            return
        }
        codec = created
        try {
            created.setCallback(
                object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(owner: MediaCodec, index: Int) {
                        if (owner !== codec || !desiredVisible.get() || closed.get()) return
                        inputQueue.addLast(index)
                        feedSafely()
                    }

                    override fun onOutputBufferAvailable(
                        owner: MediaCodec,
                        index: Int,
                        info: MediaCodec.BufferInfo,
                    ) {
                        if (owner !== codec || !desiredVisible.get() || closed.get()) return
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
                        if (owner !== codec || closed.get()) return
                        HookRuntime.log("$TAG MediaCodec 错误（第 ${recoveries + 1} 次）：${error.message}")
                        stopCodec()
                        if (desiredVisible.get() && recoveries++ < 2) {
                            val retryGen = generation.incrementAndGet()
                            pending.set(true)
                            codecHandler.post {
                                if (isStartStillValid(retryGen)) {
                                    startCodecWithRetry(retryGen, attempt = 0)
                                }
                            }
                        }
                    }
                },
                codecHandler,
            )
            created.configure(fmt, surface, null, 0)
            if (!isStartStillValid(gen)) {
                stopCodec()
                return
            }
            created.start()
            onFirstReady()
            feedSafely()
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
        val ext = extractor ?: return
        if (!desiredVisible.get() || closed.get() || inputQueue.isEmpty() || outstanding >= 2) return
        // 先领取 pending 标志再读取 requestedUs，避免 selectFrame() 期间新到的末帧请求被清零覆盖
        if (!pending.getAndSet(false)) return
        val targetUs = requestedUs.get()
        selectFrame(ext, targetUs)
        val sampleUs = ext.sampleTime
        if (sampleUs < 0L) return
        if (sampleUs == lastQueuedUs) return
        val idx = inputQueue.removeFirst()
        val buf = c.getInputBuffer(idx) ?: return
        buf.clear()
        val size = ext.readSampleData(buf, 0)
        if (size <= 0) return
        c.queueInputBuffer(idx, 0, size, sampleUs, 0)
        lastQueuedUs = sampleUs
        outstanding++
    }

    private fun selectFrame(ext: MediaExtractor, timeUs: Long) {
        val current = ext.sampleTime
        val delta = timeUs - current
        if (current < 0L || delta < 0L || delta > frameIntervalUs * 2.5) {
            ext.seekTo(timeUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            return
        }
        if (delta > frameIntervalUs * 0.5 && !ext.advance()) {
            ext.seekTo(timeUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        }
        if (delta > frameIntervalUs * 1.5 && !ext.advance()) {
            ext.seekTo(timeUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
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

    fun closeAsync(surf: Surface?, st: SurfaceTexture?) {
        if (!closed.compareAndSet(false, true)) return
        desiredVisible.set(false)
        generation.incrementAndGet()
        codecHandler.removeCallbacks(feedTask)
        codecHandler.post {
            cancelRetryOnCodecThread()
            stopCodec()
            extractor?.let { runCatching { it.release() } }
            extractor = null
            format = null
            surf?.let { runCatching { it.release() } }
            st?.let { runCatching { it.release() } }
        }
    }
}
