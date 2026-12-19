// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 封面加载协调：在列表界面中加载并展示图片。

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.util.PriorityQueue
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import okhttp3.Call
import okhttp3.OkHttpClient

/**
 * Page-owned artwork requests. Public methods are called on the UI thread; decoding stays on
 * workers.
 */
class ArtworkLoader(context: Context) {
    companion object {
        const val PRIORITY_FOCUSED = 0
        const val PRIORITY_VISIBLE = 1
        const val PRIORITY_PREFETCH = 2
        private const val MAX_PENDING = 24
        private const val MAX_BYTES = 4 * 1024 * 1024

        /** 单张封面的自动重试上限：偶发网络抖动不该让卡片一直空着。 */
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 700L

        /**
         * 视图尚未测量时的兜底下载尺寸。电视列表在首屏建卡时视图宽高都是 0，
         * 用它先把图取回来，等真正布局完成后若尺寸变化会再按精确尺寸重取。
         */
        private const val FALLBACK_COVER_WIDTH = 240
        private const val FALLBACK_COVER_HEIGHT = 320
    }

    private data class Key(
        val url: String,
        val width: Int,
        val height: Int,
        val crop: Boolean = false,
    )

    private class Binding(
        view: ImageView,
        val owner: Long,
        val url: String,
        var priority: Int,
        val width: Int,
        val height: Int,
    ) {
        val view = WeakReference(view)
        var key: Key? = null
        var applied: Key? = null
        var failed: Key? = null

        /** 失败重试次数：网络抖动或解码偶发失败时自动补一次，避免卡片永久空白。 */
        var attempts = 0
        /** 请求队列满时的延后补位次数上限，避免极端情况下无限重排。 */
        var deferred = 0
        lateinit var layout: View.OnLayoutChangeListener
        lateinit var attach: View.OnAttachStateChangeListener
    }

    private class Job(val key: Key, val owner: Long, var priority: Int, val order: Long) {
        val listeners = linkedSetOf<Binding>()
        @Volatile var cancelled = false
        @Volatile var call: Call? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val lowRam =
        (context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice ==
            true
    private val cacheBytes = (if (lowRam) 4 else 8) * 1024 * 1024
    private val cache =
        object : LruCache<Key, Bitmap>(cacheBytes) {
            override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
        }
    private val disk = ArtworkCache(File(context.applicationContext.cacheDir, "artwork-v1"))
    // This client owns its dispatcher and pool; cancelling artwork never cancels video or catalog
    // calls.
    private val http =
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    private val workers =
        Executors.newFixedThreadPool(if (lowRam) 1 else 2) { runnable ->
            Thread(runnable, "hongguotv-artwork").apply { priority = Thread.NORM_PRIORITY - 1 }
        }
    private val signal = Object()
    private val pending = PriorityQueue<Job>(11, compareBy<Job> { it.priority }.thenBy { it.order })
    private val jobs = mutableMapOf<Key, Job>()
    private val bindings = WeakHashMap<ImageView, Binding>()
    private var owner = 0L
    private var order = 0L
    @Volatile private var closed = false

    init {
        repeat(if (lowRam) 1 else 2) { workers.execute(::work) }
    }

    /**
     * Size defaults to the laid-out content bounds, including the detail page's portrait artwork.
     */
    fun load(
        view: ImageView,
        url: String,
        priority: Int = PRIORITY_VISIBLE,
        widthPx: Int = 0,
        heightPx: Int = 0,
    ) {
        if (closed) return
        val previous = bindings[view]
        if (
            previous != null &&
                previous.owner == owner &&
                previous.url == url &&
                previous.width == widthPx &&
                previous.height == heightPx
        ) {
            previous.priority = priority.coerceIn(PRIORITY_FOCUSED, PRIORITY_PREFETCH)
            previous.failed = null
            // 重新 load 是一次新的机会：不清零计数会让这张封面在耗尽重试后永久不再尝试。
            previous.attempts = 0
            previous.deferred = 0
            request(previous)
            return
        }
        if (previous != null) unbind(previous)
        view.setImageDrawable(null)
        if (url.isBlank()) return
        val binding =
            Binding(
                view,
                owner,
                url,
                priority.coerceIn(PRIORITY_FOCUSED, PRIORITY_PREFETCH),
                widthPx,
                heightPx,
            )
        binding.layout =
            View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> request(binding) }
        binding.attach =
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    request(binding)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    unbind(binding)
                }
            }
        bindings[view] = binding
        view.addOnLayoutChangeListener(binding.layout)
        view.addOnAttachStateChangeListener(binding.attach)
        request(binding)
    }

    private fun request(binding: Binding) {
        val view = binding.view.get() ?: return
        if (closed || binding.owner != owner || bindings[view] !== binding) return
        var width =
            if (binding.width > 0) binding.width
            else view.width - view.paddingLeft - view.paddingRight
        var height =
            if (binding.height > 0) binding.height
            else view.height - view.paddingTop - view.paddingBottom
        // 列表首屏建卡时视图还没走完 measure/layout，宽高都是 0。过去这里直接 return，
        // 而 OnLayoutChangeListener 只在尺寸「变化」时回调；电视上的卡片一旦以 0x0 参与
        // 布局再拿到非 0 尺寸，某些路径不会触发回调，那张封面就永久空白。
        // 现在退化到一个安全的默认尺寸先下载：尺寸算不准只影响清晰度，不影响显示。
        if (width <= 0 || height <= 0) {
            width = FALLBACK_COVER_WIDTH
            height = FALLBACK_COVER_HEIGHT
        }
        // A malformed layout cannot ask an old TV to allocate a full-screen, multi-megapixel
        // thumbnail.
        val scale = min(1.0, 1024.0 / max(width, height))
        val crop = view.scaleType == ImageView.ScaleType.CENTER_CROP
        val key =
            Key(
                binding.url,
                max(1, (width * scale).toInt()),
                max(1, (height * scale).toInt()),
                crop,
            )
        if (binding.key != key) {
            detachJob(binding)
            binding.key = key
            binding.failed = null
            binding.attempts = 0
        }
        if (binding.applied == key || binding.failed == key) return
        cache.get(key)?.let { bitmap ->
            view.setImageBitmap(bitmap)
            binding.applied = key
            return
        }
        var cancelled: Job? = null
        synchronized(signal) {
            jobs[key]?.let { job ->
                job.listeners += binding
                if (binding.priority < job.priority) {
                    val queued = pending.remove(job)
                    job.priority = binding.priority
                    if (queued) pending.add(job)
                }
                return
            }
            if (pending.size >= MAX_PENDING) {
                val worst =
                    pending.maxWithOrNull(compareBy<Job> { it.priority }.thenBy { -it.order })!!
                if (worst.priority < binding.priority) {
                    // 队列被更高优先级占满：延后补位，不能直接放弃，否则这张封面会一直空着。
                    scheduleDeferred(binding)
                    return
                }
                cancelLocked(worst)
                cancelled = worst
            }
            val job = Job(key, owner, binding.priority, ++order)
            job.listeners += binding
            jobs[key] = job
            pending += job
            signal.notifyAll()
        }
        cancelled?.call?.cancel()
    }

    private fun cancelLocked(job: Job) {
        job.cancelled = true
        pending.remove(job)
        if (jobs[job.key] === job) jobs.remove(job.key)
        job.listeners.clear()
    }

    private fun detachJob(binding: Binding) {
        val key = binding.key ?: return
        val cancelled =
            synchronized(signal) {
                jobs[key]
                    ?.takeIf { it.owner == binding.owner }
                    ?.let { job ->
                        job.listeners.remove(binding)
                        if (job.listeners.isEmpty()) {
                            cancelLocked(job)
                            job
                        } else null
                    }
            }
        cancelled?.call?.cancel()
    }

    private fun unbind(binding: Binding) {
        binding.view.get()?.let { view ->
            view.removeOnLayoutChangeListener(binding.layout)
            view.removeOnAttachStateChangeListener(binding.attach)
            if (bindings[view] === binding) bindings.remove(view)
        }
        detachJob(binding)
        binding.view.clear()
    }

    /**
     * Release every old-page listener and bitmap binding, including queued and in-flight requests.
     */
    fun cancelPage(clearMemory: Boolean = false) {
        owner++
        val old = bindings.values.toList()
        old.forEach { binding ->
            binding.view.get()?.setImageDrawable(null)
            unbind(binding)
        }
        val cancelled =
            synchronized(signal) {
                jobs.values.toList().also { list ->
                    list.forEach(::cancelLocked)
                    signal.notifyAll()
                }
            }
        cancelled.forEach { it.call?.cancel() }
        if (clearMemory) cache.evictAll()
    }

    /** Disk-only warming on the gradual worker: no bitmap allocation on startup. */
    internal fun warm(url: String) {
        // 过去这里用 startsWith("https://") 过滤，协议相对和明文地址会被整条跳过，
        // 预取等于没做。改成用同一套规范化后的结果判断。
        val target = com.hongguotv.core.normalizeCoverUrl(url)
        if (closed || target.isEmpty() || disk.get(url) != null) return
        // 与 download() 保持同一个协议选择：优先上游原协议，避免预取和正式加载各存一份缓存。
        val preferred =
            com.hongguotv.core.normalizeCoverUrl(url, upgradeInsecure = false)
                .takeIf { it.isNotEmpty() }
                ?: target
        synchronized(signal) { if (jobs.isNotEmpty()) return }
        com.hongguotv.core.RequestScope.execute(
            http.newCall(com.hongguotv.core.coverImageRequest(preferred).build()),
        ) { response ->
            if (!response.isSuccessful) return@execute
            val body = response.body ?: return@execute
            if (body.contentLength() > MAX_BYTES) return@execute
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            body.byteStream().use { input ->
                while (true) {
                    com.hongguotv.core.RequestScope.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (bytes.size() + n > MAX_BYTES) return@execute
                    bytes.write(buffer, 0, n)
                }
            }
            com.hongguotv.core.RequestScope.ensureActive()
            if (bytes.size() > 0) disk.put(url, bytes.toByteArray())
        }
    }

    fun cancelAll(clearMemory: Boolean = false) = cancelPage(clearMemory)

    @Suppress("DEPRECATION") // Android 8 devices still report the running-memory pressure levels.
    fun trimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> cache.evictAll()
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> cache.trimToSize(cacheBytes / 2)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        cancelPage(clearMemory = true)
        synchronized(signal) { signal.notifyAll() }
        workers.shutdownNow()
        // TLS socket pool disposal can block and must not happen on the UI thread.
        Thread(
                {
                    http.dispatcher.cancelAll()
                    http.connectionPool.evictAll()
                    http.dispatcher.executorService.shutdown()
                },
                "hongguotv-artwork-cleanup",
            )
            .start()
    }

    private fun work() {
        while (!closed) {
            val job =
                try {
                    synchronized(signal) {
                        while (pending.isEmpty() && !closed) signal.wait()
                        if (closed) null else pending.poll()
                    }
                } catch (_: InterruptedException) {
                    return
                } ?: return
            val bitmap =
                try {
                    if (job.cancelled) null else cache.get(job.key) ?: fetch(job)
                } catch (_: Exception) {
                    null
                } catch (_: OutOfMemoryError) {
                    cache.evictAll()
                    null
                }
            val listeners =
                synchronized(signal) {
                    if (jobs[job.key] === job) jobs.remove(job.key)
                    if (!job.cancelled && !closed && bitmap != null) cache.put(job.key, bitmap)
                    job.listeners.toList().also { job.listeners.clear() }
                }
            if (!job.cancelled && !closed)
                main.post {
                    if (job.owner == owner && !closed) {
                        listeners.forEach { binding ->
                            val view = binding.view.get()
                            if (
                                view != null && bindings[view] === binding && binding.key == job.key
                            ) {
                                if (bitmap != null) {
                                    view.setImageBitmap(bitmap)
                                    binding.applied = job.key
                                    binding.failed = null
                                    binding.attempts = 0
                                } else retryOrFail(binding)
                            }
                        }
                        refillVisible()
                    }
                }
        }
    }

    // Dropped preloads must not leave a visible card blank when a queue slot becomes free.
    private fun refillVisible() {
        val visible = Rect()
        bindings.values
            .toList()
            .filter { binding ->
                binding.applied != binding.key &&
                    binding.failed != binding.key &&
                    binding.view.get()?.getGlobalVisibleRect(visible) == true
            }
            .sortedBy { it.priority }
            .take(MAX_PENDING)
            .forEach(::request)
    }

    /**
     * 加载失败不再直接把卡片钉死为空白：先退避重试若干次，全部失败才记录失败状态。
     * 偶发的网络抖动、DNS 抖动和临时 5xx 都能被这一层吸收掉。
     */
    private fun retryOrFail(binding: Binding) {
        val key = binding.key ?: return
        val view = binding.view.get() ?: return
        if (closed || binding.owner != owner || bindings[view] !== binding) return
        if (binding.applied == key) return
        if (binding.attempts >= MAX_ATTEMPTS) {
            binding.failed = key
            return
        }
        binding.attempts++
        val delay = RETRY_DELAY_MS * binding.attempts
        main.postDelayed({
            if (closed || binding.owner != owner) return@postDelayed
            val still = binding.view.get() ?: return@postDelayed
            if (bindings[still] !== binding || binding.key != key) return@postDelayed
            binding.failed = null
            request(binding)
        }, delay)
    }

    /** 队列被高优先级占满时把这次绑定排队等待，等有槽位再补上，避免静默丢弃。 */
    private fun scheduleDeferred(binding: Binding) {
        if (binding.deferred >= MAX_ATTEMPTS) return
        binding.deferred++
        main.postDelayed({
            if (closed || binding.owner != owner) return@postDelayed
            val view = binding.view.get() ?: return@postDelayed
            if (bindings[view] !== binding) return@postDelayed
            if (binding.applied == binding.key || binding.failed == binding.key) return@postDelayed
            request(binding)
        }, RETRY_DELAY_MS * binding.deferred)
    }

    private fun fetch(job: Job): Bitmap? {
        if (job.cancelled) return null
        val cached = disk.get(job.key.url)
        if (cached != null) {
            // 缓存文件损坏（下载被截断、内容被替换成错误页、磁盘写入半成品）时解码必然失败。
            // 过去这里直接返回 null，而坏文件永远留在磁盘上，同一 URL 每次都命中坏数据，
            // 这张封面就永久空白。现在先判断缓存内容到底是不是图片：
            // 不是图片就删掉，接着走网络重新下载，一次失败不会留下后遗症。
            if (!looksLikeImage(cached)) {
                disk.remove(job.key.url)
                if (job.cancelled) return null
            } else {
                decode(job, cached)?.let { return it }
                // 文件头正常却解不出来，多半是超大图超出内存预算：保留缓存，避免反复重新下载。
                return null
            }
        }
        return decode(job, download(job) ?: return null)
    }

    /**
     * 只看文件头判断缓存里躺着的到底是不是图片，不解码像素。
     * 这里刻意不依赖平台的 `BitmapFactory`：它对非法数据的行为各版本不一致，
     * 而缓存损坏的典型形态（HTML 错误页、全 0 半截写入、被截断）都没有图片容器魔数。
     */
    private fun looksLikeImage(b: ByteArray): Boolean {
        if (b.isEmpty()) return false
        fun at(offset: Int, vararg expected: Int): Boolean {
            if (b.size < offset + expected.size) return false
            return expected.indices.all { (b[offset + it].toInt() and 0xFF) == expected[it] }
        }
        return at(0, 0x89, 0x50, 0x4E, 0x47) || // PNG
            at(0, 0xFF, 0xD8, 0xFF) || // JPEG
            at(0, 0x47, 0x49, 0x46, 0x38) || // GIF
            (at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50)) || // WEBP
            at(4, 0x66, 0x74, 0x79, 0x70) || // HEIF/AVIF
            at(0, 0x42, 0x4D) || // BMP
            at(0, 0x00, 0x00, 0x01, 0x00) // ICO
    }

    /** 从网络读取一张封面；失败返回 null，由上层做退避重试。 */
    private fun download(job: Job): ByteArray? {
        if (job.cancelled) return null
        // 上游偶尔给出协议相对或明文地址：这里再兜底一次，避免 OkHttp 在解析阶段就抛异常，
        // 让整张卡片变成永久空白（异常会被 work() 吞成 null，用户看不到任何提示）。
        val secure = com.hongguotv.core.normalizeCoverUrl(job.key.url)
        if (secure.isEmpty()) return null
        // 优先用上游原协议：CDN 双栈时原协议一定通，升级只是补救手段。
        // 这样正常情况下一张封面只发一次请求，不会平白多打一次 CDN。
        val preferred =
            com.hongguotv.core.normalizeCoverUrl(job.key.url, upgradeInsecure = false)
                .takeIf { it.isNotEmpty() }
                ?: secure
        // 必须带上 UA / Referer：CDN 有防盗链，裸请求会被回 403 或空白图，
        // 这正是「手机上能显示、电视上不显示」的直接原因（手机端走的是同一份请求头）。
        // 注意用 runCatching：握手失败会抛异常，而 work() 里 catch 掉就再也不会走下面的回退，
        // 那等于「换协议重试」这个改动自己制造了新的永久空白。
        runCatching { fetchBytes(job, preferred) }.getOrNull()?.let { return it }
        if (job.cancelled) return null
        // 原协议取不到（明文被墙、端口不通、连接被重置）时再试 HTTPS 版本。
        // 只在这条补救路径上换协议，正常路径仍是一请求一张图。
        if (secure == preferred) return null
        return runCatching { fetchBytes(job, secure) }.getOrNull()
    }
    /** 真正发一次请求并读完响应体；失败返回 null。 */
    private fun fetchBytes(job: Job, target: String): ByteArray? {
        if (job.cancelled) return null
        val call = http.newCall(com.hongguotv.core.coverImageRequest(target).build())
        job.call = call
        if (job.cancelled) {
            call.cancel()
            return null
        }
        return call.execute().use { response ->
            val body = response.body ?: return null
            if (!response.isSuccessful || body.contentLength() > MAX_BYTES) return null
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            body.byteStream().use { input ->
                while (!job.cancelled) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (out.size() + count > MAX_BYTES) return null
                    out.write(buffer, 0, count)
                }
            }
            if (job.cancelled) return null
            // 读到一半断开时不能把残缺数据写进磁盘缓存。
            if (body.contentLength() > 0 && out.size().toLong() != body.contentLength()) return null
            out.toByteArray().also { disk.put(job.key.url, it) }
        }
    }

    /** 把字节解码成目标尺寸的位图；字节不是有效图片或超出内存预算时返回 null。 */
    private fun decode(job: Job, bytes: ByteArray): Bitmap? {
        if (job.cancelled) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..32768 || bounds.outHeight !in 1..32768) return null
        // Fit or cover the measured target without decode-time cropping; ImageView applies
        // CENTER_CROP / FIT_CENTER framing cleanly at render time.
        val targetScale =
            if (job.key.crop)
                max(
                    job.key.width.toDouble() / bounds.outWidth,
                    job.key.height.toDouble() / bounds.outHeight,
                )
            else
                min(
                    job.key.width.toDouble() / bounds.outWidth,
                    job.key.height.toDouble() / bounds.outHeight,
                )
        val maxEdge = max(1024, max(job.key.width, job.key.height) * 2)
        val fit =
            min(
                1.0,
                min(targetScale, maxEdge.toDouble() / max(bounds.outWidth, bounds.outHeight)),
            )
        val width = max(1, (bounds.outWidth * fit).toInt())
        val height = max(1, (bounds.outHeight * fit).toInt())
        var sample = 1
        while (
            bounds.outWidth / (sample * 2) >= width && bounds.outHeight / (sample * 2) >= height
        ) sample *= 2
        if (
            (bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) >
                (if (lowRam) 2 else 4) * 1024 * 1024
        )
            return null
        val options =
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        if (job.cancelled) {
            decoded.recycle()
            return null
        }
        val result =
            try {
                Bitmap.createScaledBitmap(decoded, width, height, true)
            } catch (problem: Throwable) {
                decoded.recycle()
                throw problem
            }
        if (result !== decoded) decoded.recycle()
        if (job.cancelled) {
            result.recycle()
            return null
        }
        return result
    }
}
