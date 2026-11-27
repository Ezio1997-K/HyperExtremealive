package com.frederic22.hyperextreme.hook

import android.content.res.AssetManager
import com.frederic22.hyperextreme.data.AliveStore
import com.frederic22.hyperextreme.data.AliveStyleSpec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.LinkedHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Inflater

/**
 * 遮罩帧序列解码与 LRU 缓存（留光 / 星月 / 轻启 / 山脉 / 银河共用，全系列统一 720×720）。
 *
 * 性能优化要点：
 * 1. 留光保持原 3 通道 RGB888（1.48 MB/帧，12 帧 LRU ≈ 17.8 MB）；
 *    星月 / 轻启 / 山脉 / 银河仅 G 通道有效，改用单通道 `GL_LUMINANCE`（518 KB/帧），
 *    同等 ~18 MB 预算下缓存容量提升至 36 帧，且纹理上传带宽下降 3 倍；
 * 2. 3 线程并行解码池（`allowCoreThreadTimeOut` 15s 自动回收）：每线程独立复用各自的
 *    `Inflater` 与 scratch 缓冲，按帧号在 `pending` 集合去重，切样式/停渲染时立即清空队列；
 * 3. 按需构建灰度/衬纸偏移 `GrayFrame`：仅在开启锁屏景深或 `hasRear == true`（留光）时执行，
 *    且直接从堆内 `ByteArray` 读取（零 `DirectByteBuffer.get()` 开销）。
 */
internal object AliveMaskFrames {

    const val SIZE = 720
    const val FRAMES = 61
    const val END_MICROS = 483_667L
    const val FPS = 120

    private const val CACHE_MAX_RGB = 12
    private const val CACHE_MAX_LUMA = 36
    private const val RAW_RGB_BYTES = SIZE * SIZE * 3
    private const val LUMA_BYTES = SIZE * SIZE
    private const val WORKER_THREADS = 3

    @Volatile
    private var config: AliveStyleSpec.MaskConfig =
        AliveStyleSpec.maskOf(AliveStore.STYLE_LIUGUANG)!!

    /** 是否需要在解码阶段构建 `GrayFrame`（锁屏景深开启或样式含 R 通道衬纸时为 true）。 */
    @Volatile
    private var needGray = true

    /** 配置代次：切换样式或停止渲染时递增，正在后台解码的旧任务结果直接丢弃。 */
    @Volatile
    private var generation = 0

    private var assets: AssetManager? = null

    /** 每条解码工作线程独享的 Inflater 与堆内 scratch 缓冲，线程空闲超时退出时自动回收。 */
    private class WorkerLocal {
        val inflater = Inflater()
        val rgbScratch = ByteArray(RAW_RGB_BYTES)
        var lumaScratch: ByteArray? = null

        fun lumaBuf(): ByteArray = lumaScratch ?: ByteArray(LUMA_BYTES).also { lumaScratch = it }

        fun close() {
            runCatching { inflater.end() }
            lumaScratch = null
        }
    }

    private val workerLocals = ThreadLocal<WorkerLocal>()
    private val workerSeq = AtomicInteger(0)
    private val workerQueue = LinkedBlockingQueue<Runnable>()

    /** 3 线程并行解码池：息屏小核下并发解压；15s 无任务自动收缩释放线程与 native Inflater。 */
    private val worker = ThreadPoolExecutor(
        WORKER_THREADS,
        WORKER_THREADS,
        15L,
        TimeUnit.SECONDS,
        workerQueue,
        { r ->
            Thread(
                {
                    try {
                        r.run()
                    } finally {
                        workerLocals.get()?.close()
                        workerLocals.remove()
                    }
                },
                "HX-AliveMask-${workerSeq.incrementAndGet()}",
            ).apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 1
            }
        },
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val lock = Any()

    /** 当前样式对应通道尺寸的 direct buffer 复用池（留光 1.48MB，其余 4 样式 518KB）。 */
    private val pool = ArrayDeque<ByteBuffer>(CACHE_MAX_LUMA)

    /** 上一帧交出去给 GL 上传的 buffer，淘汰复用时跳过它，防止并发 worker 覆盖正在上传的内存。 */
    private var inUse: ByteBuffer? = null

    /** LRU（accessOrder = true）：留光 12 帧 / 单通道样式 36 帧，两端常驻不淘汰。 */
    private val cache = LinkedHashMap<Int, ByteBuffer>(48, 0.75f, true)

    /** 已经排队/正在解压的帧号，多线程按帧号严格去重。 */
    private val pending = HashSet<Int>()

    /** 诊断：本次 AOD 会话累计解码数。 */
    @Volatile
    var decodedCount = 0
        private set

    /** 当前样式是否采用单通道 `GL_LUMINANCE`（仅留光为 false，其余 4 样式为 true）。 */
    fun isSingleChannel(): Boolean = !config.hasRear

    fun frameBytes(): Int = if (isSingleChannel()) LUMA_BYTES else RAW_RGB_BYTES

    private fun cacheMaxFor(c: AliveStyleSpec.MaskConfig): Int =
        if (c.hasRear) CACHE_MAX_RGB else CACHE_MAX_LUMA

    private fun frameBytesFor(c: AliveStyleSpec.MaskConfig): Int =
        if (c.hasRear) RAW_RGB_BYTES else LUMA_BYTES

    fun totalFrames(): Int = config.totalFrames

    fun lastFrameIndex(): Int = (config.totalFrames - 1).coerceAtLeast(0)

    fun currentStep(): Int = config.step

    fun resetStats() {
        decodedCount = 0
    }

    /** 切换到指定样式的遮罩配置（切换样式时清空旧缓存、清任务队列并递增代次）。 */
    fun configure(spec: AliveStyleSpec.MaskConfig, buildGrayOnDecode: Boolean) {
        synchronized(lock) {
            needGray = buildGrayOnDecode
            if (config == spec) return
            generation++
            config = spec
            cache.clear()
            pool.clear()
            pending.clear()
            grayCache.clear()
            inUse = null
            workerQueue.clear()
        }
        decodedCount = 0
    }

    private fun putLocked(index: Int, buf: ByteBuffer, c: AliveStyleSpec.MaskConfig) {
        val maxCap = cacheMaxFor(c)
        val expectBytes = frameBytesFor(c)
        val last = (c.totalFrames - 1).coerceAtLeast(0)
        cache[index] = buf
        while (cache.size > maxCap) {
            // 遍历 entries 直接读 it.value，避免在迭代 accessOrder=true 的 LinkedHashMap 时调用 get() 修改 modCount
            val victim = cache.entries.firstOrNull {
                it.key != 0 && it.key != last && it.value !== inUse
            }?.key ?: cache.keys.firstOrNull { it != 0 && it != last } ?: break
            val v = cache.remove(victim) ?: break
            if (v !== inUse && v.capacity() == expectBytes && pool.size < maxCap) {
                pool.addLast(v)
            }
        }
    }

    /** 绑定模块 APK 的 AssetManager（不能用 SystemUI 的 ctx.assets）。 */
    fun attach(am: AssetManager?) {
        assets = am
    }

    fun detach() {
        synchronized(lock) {
            generation++
            cache.clear()
            pool.clear()
            pending.clear()
            grayCache.clear()
            inUse = null
            workerQueue.clear()
        }
        assets = null
    }

    /** 灰度缩略图边长（720 / 2 = 360）：给主体层做逐帧同源裁切。 */
    const val GT = 360

    private val grayCache = object : LinkedHashMap<Int, GrayFrame>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, GrayFrame>) =
            size > cacheMaxFor(config)
    }

    class GrayFrame(val gray: IntArray, val rearOff: FloatArray)

    fun peekGray(index: Int): GrayFrame? {
        val i = index.coerceIn(0, lastFrameIndex())
        val single: Boolean
        val scanRear: Boolean
        synchronized(lock) {
            grayCache[i]?.let { return it }
            single = !config.hasRear
            scanRear = config.hasRear
        }
        val buf = peek(i) ?: return null
        val frame = buildGrayFromBuffer(buf, single, scanRear)
        synchronized(lock) { grayCache[i] = frame }
        return frame
    }

    /** 直接从刚解压出来的堆内 RGB ByteArray 构建灰度与纸背偏移（零 DirectByteBuffer.get() 调用）。 */
    private fun buildGrayFromRgbArray(rgb: ByteArray, scanRear: Boolean): GrayFrame {
        val step = SIZE / GT
        val out = IntArray(GT * GT)
        var gx0 = GT; var gx1 = -1; var gy0 = GT; var gy1 = -1
        var rx0 = GT; var rx1 = -1; var ry0 = GT; var ry1 = -1
        val stride = SIZE * 3
        val xStep = 3 * step
        for (y in 0 until GT) {
            var si = (y * step) * stride + 1
            val di = y * GT
            for (x in 0 until GT) {
                val v = rgb[si].toInt() and 0xFF
                out[di + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                if (scanRear) {
                    if (v > 8) {
                        if (x < gx0) gx0 = x
                        if (x > gx1) gx1 = x
                        if (y < gy0) gy0 = y
                        if (y > gy1) gy1 = y
                    }
                    if ((rgb[si - 1].toInt() and 0xFF) > 8) {
                        if (x < rx0) rx0 = x
                        if (x > rx1) rx1 = x
                        if (y < ry0) ry0 = y
                        if (y > ry1) ry1 = y
                    }
                }
                si += xStep
            }
        }
        val rearOff = if (!scanRear || rx1 < 0 || gx1 < 0) {
            floatArrayOf(0f, 0f)
        } else {
            floatArrayOf(
                ((rx0 + rx1) - (gx0 + gx1)) / 2f / GT,
                ((ry0 + ry1) - (gy0 + gy1)) / 2f / GT,
            )
        }
        return GrayFrame(out, rearOff)
    }

    /** 从单通道 G-only ByteArray 构建灰度图（无 R 通道衬纸，rearOff 恒 0）。 */
    private fun buildGrayFromLumaArray(luma: ByteArray): GrayFrame {
        val step = SIZE / GT
        val out = IntArray(GT * GT)
        for (y in 0 until GT) {
            var si = (y * step) * SIZE
            val di = y * GT
            for (x in 0 until GT) {
                val v = luma[si].toInt() and 0xFF
                out[di + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                si += step
            }
        }
        return GrayFrame(out, floatArrayOf(0f, 0f))
    }

    /** 兜底：当缓存里已有 ByteBuffer 但未生成灰度（如运行时开启景深）时按通道格式构造。 */
    private fun buildGrayFromBuffer(buf: ByteBuffer, singleChannel: Boolean, scanRear: Boolean): GrayFrame {
        val dup = buf.duplicate()
        dup.position(0)
        return if (singleChannel && dup.remaining() == LUMA_BYTES) {
            val tmp = ByteArray(LUMA_BYTES)
            dup.get(tmp)
            buildGrayFromLumaArray(tmp)
        } else {
            val tmp = ByteArray(RAW_RGB_BYTES)
            dup.get(tmp, 0, minOf(tmp.size, dup.remaining()))
            buildGrayFromRgbArray(tmp, scanRear)
        }
    }

    fun indexOf(micros: Long): Int {
        val c = config
        if (micros <= 0L) return 0
        if (micros >= c.endMicros) return c.totalFrames - 1
        val raw = Math.round(micros * c.fps / 1_000_000f).coerceIn(0, c.frames - 1)
        val q = (raw / c.step) * c.step
        return if (c.useStartEnd) q + 1 else q
    }

    private fun framePath(c: AliveStyleSpec.MaskConfig, index: Int): String {
        val dir = "alive/masks/${c.folder}"
        if (!c.useStartEnd) {
            val i = index.coerceIn(0, c.frames - 1)
            return "$dir/${i.toString().padStart(3, '0')}.rgbz"
        }
        return when {
            index <= 0 -> "$dir/start.rgbz"
            index >= c.frames + 1 -> "$dir/end.rgbz"
            else -> "$dir/${(index - 1).toString().padStart(3, '0')}.rgbz"
        }
    }

    fun has(index: Int): Boolean {
        val i = index.coerceIn(0, lastFrameIndex())
        synchronized(lock) { return cache.containsKey(i) }
    }

    /** 取一帧 720×720 像素缓冲区（GL 线程调用）。未命中返回 null 并异步解压。 */
    fun peek(index: Int): ByteBuffer? {
        val i = index.coerceIn(0, lastFrameIndex())
        synchronized(lock) {
            val b = cache[i]
            if (b != null) {
                inUse = b
                return b
            }
        }
        prefetch(i, 1, config.step)
        return null
    }

    /** 预取 `from` 起连续 `count` 帧（多线程并行，按帧号去重）。 */
    fun prefetch(from: Int, count: Int = 3, step: Int = 1) {
        val a = assets ?: return
        if (count <= 0 || step == 0) return
        val snapCfg: AliveStyleSpec.MaskConfig
        val snapGen: Int
        val snapGray: Boolean
        synchronized(lock) {
            snapCfg = config
            snapGen = generation
            snapGray = needGray
        }
        val last = (snapCfg.totalFrames - 1).coerceAtLeast(0)
        for (k in 0 until count) {
            val i = (from + k * step).coerceIn(0, last)
            val need = synchronized(lock) {
                snapGen == generation && !cache.containsKey(i) && pending.add(i)
            }
            if (!need) continue
            worker.execute {
                // 最外层异常兜底：防止任何后台解码或缓存异常向上抛出导致 SystemUI 崩溃
                runCatching {
                    if (snapGen != generation) return@runCatching
                    val pair = runCatching { decodeOnWorker(a, snapCfg, snapGen, i, snapGray) }.getOrNull()
                    synchronized(lock) {
                        if (snapGen != generation) return@synchronized
                        pending.remove(i)
                        if (pair != null) {
                            putLocked(i, pair.buf, snapCfg)
                            if (pair.gray != null) grayCache[i] = pair.gray
                            decodedCount++
                        }
                    }
                }.onFailure {
                    runCatching {
                        synchronized(lock) {
                            if (snapGen == generation) pending.remove(i)
                        }
                    }
                }
            }
        }
    }

    private class WorkerResult(val buf: ByteBuffer, val gray: GrayFrame?)

    private fun decodeOnWorker(
        a: AssetManager,
        c: AliveStyleSpec.MaskConfig,
        snapGen: Int,
        index: Int,
        wantGray: Boolean,
    ): WorkerResult? {
        val name = framePath(c, index)
        val comp = a.open(name, AssetManager.ACCESS_STREAMING).use { it.readBytes() }
        if (snapGen != generation) return null
        val local = workerLocals.get() ?: WorkerLocal().also { workerLocals.set(it) }
        val rgb = local.rgbScratch
        val inflater = local.inflater
        inflater.reset()
        inflater.setInput(comp)
        var off = 0
        while (off < RAW_RGB_BYTES && !inflater.finished()) {
            val n = inflater.inflate(rgb, off, RAW_RGB_BYTES - off)
            if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
            off += n
        }
        if (snapGen != generation) return null

        val singleChannel = !c.hasRear
        val targetBytes = if (singleChannel) LUMA_BYTES else RAW_RGB_BYTES
        val buf = synchronized(lock) {
            if (snapGen == generation) {
                val b = pool.removeLastOrNull()
                if (b != null && b.capacity() == targetBytes) b else null
            } else {
                null
            }
        } ?: ByteBuffer.allocateDirect(targetBytes)
        buf.clear()
        buf.order(ByteOrder.nativeOrder())
        if (singleChannel) {
            val luma = local.lumaBuf()
            var si = 1
            for (di in 0 until LUMA_BYTES) {
                luma[di] = rgb[si]
                si += 3
            }
            buf.put(luma, 0, LUMA_BYTES)
        } else {
            buf.put(rgb, 0, RAW_RGB_BYTES)
        }
        buf.position(0)
        val gray = if (wantGray) buildGrayFromRgbArray(rgb, c.hasRear) else null
        return WorkerResult(buf, gray)
    }
}
