package com.music.laya.platform

import com.music.laya.data.Http
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

actual object NetHttp {
    private val derived = ConcurrentHashMap<Triple<Boolean, Long?, Long?>, OkHttpClient>()

    private fun clientFor(request: HttpRequest): OkHttpClient {
        val useAppProxy = request.useAppProxyWhenEnabled
        val call = request.callTimeoutMs
        val connect = request.connectTimeoutMs
        val base = if (useAppProxy) Http.catalogClient else Http.client
        if (call == null && connect == null) return base
        return derived.getOrPut(Triple(useAppProxy, call, connect)) {
            base.newBuilder().apply {
                call?.let { callTimeout(it, TimeUnit.MILLISECONDS) }
                connect?.let { connectTimeout(it, TimeUnit.MILLISECONDS) }
            }.build()
        }
    }

    private fun buildOkHttpRequest(request: HttpRequest): Request {
        val body = request.body ?: if (request.method in setOf("POST", "PUT", "PATCH")) ByteArray(0) else null
        return Request.Builder().url(request.url)
            .method(request.method, body?.toRequestBody(request.contentType?.toMediaTypeOrNull()))
            .apply { request.headers.forEach { (k, v) -> header(k, v) } }
            .build()
    }

    actual fun execute(request: HttpRequest): HttpResponse {
        try {
            clientFor(request).newCall(buildOkHttpRequest(request)).execute().use { r ->
                return r.toHttpResponse(request.maxResponseBytes)
            }
        } catch (e: IOException) {
            throw HttpException(e.message ?: "http failure", e)
        } catch (e: IllegalArgumentException) {
            throw HttpException(e.message ?: "bad request", e)
        }
    }

    actual suspend fun executeSuspend(request: HttpRequest): HttpResponse = suspendCancellableCoroutine { cont ->
        val call = try {
            clientFor(request).newCall(buildOkHttpRequest(request))
        } catch (e: IllegalArgumentException) {
            cont.resumeWithException(HttpException(e.message ?: "bad request", e))
            return@suspendCancellableCoroutine
        }
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(HttpException(e.message ?: "http failure", e))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val parsed = response.use { it.toHttpResponse(request.maxResponseBytes) }
                    if (cont.isActive) cont.resume(parsed)
                } catch (e: IOException) {
                    if (cont.isActive) cont.resumeWithException(HttpException(e.message ?: "http failure", e))
                }
            }
        })
    }

    private fun Response.toHttpResponse(maxBytes: Int?): HttpResponse {
        val bytes = if (maxBytes == null) body.bytes() else {
            val source = body.source()
            source.request(maxBytes.toLong())
            source.readByteArray(minOf(maxBytes.toLong(), source.buffer.size))
        }
        return HttpResponse(code, headers.toMultimap(), bytes, request.url.toString())
    }
}
