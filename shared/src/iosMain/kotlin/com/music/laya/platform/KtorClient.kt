package com.music.laya.platform

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.darwin.Darwin
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSNumber
import platform.objc.OBJC_ASSOCIATION_RETAIN_NONATOMIC
import platform.objc.objc_setAssociatedObject
import platform.objc.sel_registerName

actual fun ktorClient(config: HttpClientConfig<*>.() -> Unit): HttpClient = HttpClient(Darwin) { config() }

/**
 * Marks the session configuration the way YTMUWGMarkCatalogConfiguration does
 * (an associated object keyed by the `layaCatalogRoute` selector), which the
 * proxy reads when the session is created.
 */
@OptIn(ExperimentalForeignApi::class)
actual fun catalogKtorClient(config: HttpClientConfig<*>.() -> Unit): HttpClient = HttpClient(Darwin) {
    engine {
        configureSession {
            objc_setAssociatedObject(
                this,
                sel_registerName("layaCatalogRoute"),
                NSNumber(bool = true),
                OBJC_ASSOCIATION_RETAIN_NONATOMIC,
            )
        }
    }
    config()
}
