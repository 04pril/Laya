package com.music.laya.platform

import com.music.laya.data.Http
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.RequestBody

actual fun ktorClient(config: HttpClientConfig<*>.() -> Unit): HttpClient = HttpClient(OkHttp) {
    // Same OkHttp instance ExoPlayer streams through — see Http.
    engine { preconfigured = Http.client }
    config()
}

actual fun catalogKtorClient(
    retryOnConnectionFailure: Boolean,
    config: HttpClientConfig<*>.() -> Unit,
): HttpClient = HttpClient(OkHttp) {
    engine {
        preconfigured = if (retryOnConnectionFailure) Http.catalogClient
        else Http.catalogClient.newBuilder()
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val request = chain.request()
                val body = request.body
                if (body == null) chain.proceed(request)
                else chain.proceed(request.newBuilder().method(request.method, object : RequestBody() {
                    override fun isOneShot() = true
                    override fun contentType() = body.contentType()
                    override fun contentLength() = body.contentLength()
                    override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
                }).build())
            }
            .build()
    }
    config()
}
