package com.music.laya.platform

import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.HttpResponse as KtorResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

actual object NetHttp {
    private fun HttpClientConfig<*>.configureNetHttp() {
        expectSuccess = false
        followRedirects = true
        install(HttpTimeout)
    }

    private val client by lazy { ktorClient { configureNetHttp() } }
    private val proxiedClient by lazy { catalogKtorClient { configureNetHttp() } }

    actual suspend fun executeSuspend(request: HttpRequest): HttpResponse = try {
        val statement = (if (request.useAppProxyWhenEnabled) proxiedClient else client).prepareRequest(request.url) {
            method = HttpMethod.parse(request.method)
            request.headers.forEach { (k, v) -> header(k, v) }
            request.contentType?.let { contentType(ContentType.parse(it)) }
            request.body?.let { setBody(it) }
                ?: if (request.method in setOf("POST", "PUT", "PATCH")) setBody(ByteArray(0)) else Unit
            timeout {
                request.callTimeoutMs?.let { requestTimeoutMillis = it }
                request.connectTimeoutMs?.let { connectTimeoutMillis = it }
            }
        }
        val limit = request.maxResponseBytes
        if (limit == null) {
            val r = statement.execute()
            r.toHttpResponse(r.bodyAsBytes())
        } else {
            statement.execute { r -> r.toHttpResponse(r.readPrefix(limit.toLong())) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw HttpException(e.message ?: "http failure", e)
    }

    actual fun execute(request: HttpRequest): HttpResponse = runBlocking { executeSuspend(request) }

    private fun KtorResponse.toHttpResponse(bytes: ByteArray) =
        HttpResponse(status.value, headers.entries().associate { it.key to it.value }, bytes, call.request.url.toString())

    private suspend fun KtorResponse.readPrefix(maxBytes: Long): ByteArray {
        val channel = bodyAsChannel()
        val out = okio.Buffer()
        val buffer = ByteArray(minOf(32 * 1024L, maxBytes).toInt())
        while (out.size < maxBytes) {
            val n = channel.readAvailable(buffer, 0, minOf(buffer.size.toLong(), maxBytes - out.size).toInt())
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.readByteArray()
    }

    /**
     * The first [maxBytes] of [url]'s body and the status; the rest is never downloaded, even from a host that ignores
     * the Range in [headers] and starts sending the whole file. Fails as [execute] does after [timeoutMs].
     */
    suspend fun readHead(url: String, headers: Map<String, String>, maxBytes: Long, timeoutMs: Long): Pair<Int, ByteArray> = try {
        withTimeoutOrNull(timeoutMs) {
            client.prepareGet(url) {
                headers.forEach { (k, v) -> header(k, v) }
            }.execute { r ->
                r.status.value to r.readPrefix(maxBytes)
            }
        } ?: throw HttpException("read timed out after ${timeoutMs}ms", null)
    } catch (e: HttpException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw HttpException(e.message ?: "http failure", e)
    }

    /**
     * A GET whose body is read only until [readBytes] have arrived; the rest is never downloaded (leaving
     * `execute` drops the connection). Answers the status, the Content-Type and whether [readBytes] arrived.
     * Fails, as [execute] does, when nothing settles within [timeoutMs] (a body that stalls included).
     */
    fun probe(url: String, headers: Map<String, String>, readBytes: Long, timeoutMs: Long): Triple<Int, String?, Boolean> = try {
        runBlocking {
            withTimeoutOrNull(timeoutMs) {
                client.prepareGet(url) {
                    headers.forEach { (k, v) -> header(k, v) }
                }.execute { r ->
                    val channel = r.bodyAsChannel()
                    val buffer = ByteArray(16 * 1024)
                    var got = 0L
                    while (got < readBytes) {
                        val n = channel.readAvailable(buffer, 0, buffer.size)
                        if (n < 0) break
                        got += n
                    }
                    Triple(r.status.value, r.headers["Content-Type"], got >= readBytes)
                }
            } ?: throw HttpException("probe timed out after ${timeoutMs}ms", null)
        }
    } catch (e: HttpException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw HttpException(e.message ?: "http failure", e)
    }
}
