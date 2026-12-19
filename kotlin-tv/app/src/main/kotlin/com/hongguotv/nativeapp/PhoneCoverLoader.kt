// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import okhttp3.OkHttpClient

/** Session-local thumbnails, read on a phone worker, never on the television UI thread. */
internal class PhoneCoverLoader(private val http: OkHttpClient) {
    @Volatile private var closed = false
    private val cache = linkedMapOf<String, String>()
    fun load(url: String): String {
        check(!closed)
        if (url.isBlank()) return ""
        synchronized(cache) { cache[url] }?.let { return it }
        // 与电视端共用同一套封面地址整理规则：协议相对、转义斜杠、&amp; 都会在这里被修好。
        // 过去这里直接把上游字符串交给 OkHttp，坏地址会在解析阶段抛异常，整个搜索页的封面都不显示。
        // 注意这里传 upgradeInsecure=false：手机控制台是把地址交给「本机」的 OkHttp 去取图，
        // 协议该不该升级由上游地址自己决定（artwork 已按 secureOnly=false 保留原协议）。
        // 这里若再强行升级，会把 http 地址改成 https，反而取不到只在 80 上放图的 CDN。
        val target = com.hongguotv.core.normalizeCoverUrl(url, upgradeInsecure = false)
        check(target.isNotEmpty()) { "封面地址不可用" }
        val bytes = fetch(url, target) ?: error("封面读取失败")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "封面格式无法识别" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 480) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }) ?: error("封面解码失败")
        val out = ByteArrayOutputStream()
        try { check(decoded.compress(Bitmap.CompressFormat.JPEG, 80, out)) }
        finally { decoded.recycle() }
        require(out.size() <= 160 * 1024) { "缩略图过大" }
        val image = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        synchronized(cache) {
            check(!closed)
            cache[url] = image
            while (cache.size > 16) cache.remove(cache.keys.first())
        }
        return image
    }
    /**
     * 取一张封面的原始字节。
     *
     * 优先用控制台给定的地址（该地址已保留上游协议）。只有它「取不到」时才换一个协议再试：
     * 换协议属于补救手段，正常路径必须一次命中，否则既慢又会打到多余的 CDN 请求。
     * 这条退让顺序与电视端 `ArtworkLoader.download()` 一致，两端不能对同一地址给出不同结论。
     */
    private fun fetch(url: String, target: String): ByteArray? {
        if (closed) return null
        runCatching { read(target) }.getOrNull()?.let { return it }
        if (closed) return null
        // 首选的地址已经试过且失败，这时才考虑另一个协议。
        val secure = com.hongguotv.core.normalizeCoverUrl(url)
        val plain = com.hongguotv.core.normalizeCoverUrl(url, upgradeInsecure = false)
        val alternative = if (target == secure) plain else secure
        if (alternative.isEmpty() || alternative == target) return null
        return runCatching { read(alternative) }.getOrNull()
    }
    /** 发一次请求并读完响应体；不合法时抛异常，由 [fetch] 决定是否换地址重试。 */
    private fun read(target: String): ByteArray {
        // 与电视端共用同一份请求头（UA / Referer）：CDN 有防盗链，裸请求会被回 403 或空白图。
        val bytes = http.newCall(com.hongguotv.core.coverImageRequest(target).build()).execute().use { response ->
            check(response.isSuccessful) { "封面读取失败" }
            val body = response.body ?: error("封面为空")
            require(body.contentLength() <= 4 * 1024 * 1024) { "封面过大" }
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(out.size() + n <= 4 * 1024 * 1024) { "封面过大" }
                    out.write(buffer, 0, n)
                }
            }
            out.toByteArray()
        }
        return bytes
    }
    fun close() {
        closed = true
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
        synchronized(cache) { cache.clear() }
    }
}
