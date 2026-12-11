package com.ab0x.sunnahradio

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.util.concurrent.TimeUnit

object Net {
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    class HttpResult(val code: Int, val body: String)

    fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResult = call(url, "GET", headers, null)

    fun post(url: String, headers: Map<String, String> = emptyMap(), body: String = ""): HttpResult =
        call(url, "POST", headers, body)

    private fun call(url: String, method: String, headers: Map<String, String>, body: String?): HttpResult {
        val b = Request.Builder().url(url).header("User-Agent", UA)
        headers.forEach { (k, v) -> b.header(k, v) }
        b.method(method, body?.toByteArray()?.toRequestBody())
        client.newCall(b.build()).execute().use { r -> return HttpResult(r.code, r.body.string()) }
    }
}

/** NewPipeExtractor's network access, through OkHttp. */
class NpDownloader : Downloader() {
    override fun execute(request: org.schabi.newpipe.extractor.downloader.Request): Response {
        val b = Request.Builder().url(request.url()).header("User-Agent", Net.UA)
        request.headers().forEach { (name, values) ->
            b.removeHeader(name)
            values.forEach { b.addHeader(name, it) }
        }
        b.method(request.httpMethod(), request.dataToSend()?.toRequestBody())
        Net.client.newCall(b.build()).execute().use { r ->
            if (r.code == 429) throw ReCaptchaException("reCaptcha Challenge requested", request.url())
            return Response(r.code, r.message, r.headers.toMultimap(), r.body.string(), r.request.url.toString())
        }
    }
}
