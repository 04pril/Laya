package com.music.laya.data.sources.lossless

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.time.Instant

class TidalTokenCacheTest {
    @Test
    fun lateUnauthorizedResponseCannotInvalidateTheReplacementToken() = runBlocking {
        val cache = TidalTokenCache()
        val old = cache.get { TidalTokenCache.Token("fixture-token", Instant.DISTANT_FUTURE) }
        cache.reject(old)
        val replacement = cache.get { TidalTokenCache.Token("fixture-token", Instant.DISTANT_FUTURE) }
        cache.reject(old)
        assertSame(replacement, cache.get { error("Stale authorization failure evicted the replacement") })
    }
}
