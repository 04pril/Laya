package com.music.laya.data.settings

import com.my.kizzy.rpc.UserInfo
import com.russhwolf.settings.MapSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DiscordAccountSettingsTest {
    @Test
    fun backupsCannotReadOrChangeTheLocalRefusal() {
        val host = init()
        AppSettings.setDiscordToken("fixture-one")
        val beforeRefusal = AppSettings.exportPrefs()
        assertTrue(AppSettings.refuseDiscordSignIn(AppSettings.discordSignIn.value))
        assertFalse("discord_sign_in_refused" in AppSettings.exportPrefs())

        AppSettings.importPrefs(beforeRefusal)
        assertEquals("fixture-one", host.discordToken)
        assertTrue(AppSettings.discordSignIn.value.refused)

        AppSettings.setDiscordToken("fixture-two")
        AppSettings.importPrefs(mapOf("discord_sign_in_refused" to true))
        assertEquals("fixture-two", host.discordToken)
        assertFalse(AppSettings.discordSignIn.value.refused)
    }

    @Test
    fun verifiedProfileFollowsItsTokenAndIgnoresAStaleRefresh() {
        val host = init()
        val alice = UserInfo("1", "alice", "Alice", "https://example.invalid/alice")
        val bob = UserInfo("2", "bob", "Bob", "https://example.invalid/bob")
        AppSettings.setDiscordToken("fixture-one", alice)
        val oldSignIn = AppSettings.discordSignIn.value
        AppSettings.refuseDiscordSignIn(oldSignIn)
        AppSettings.setDiscordToken("fixture-two", bob)
        AppSettings.setDiscordToken("fixture-two")
        AppSettings.updateDiscordProfile(oldSignIn, alice)
        AppSettings.reload()

        val profile = checkNotNull(AppSettings.discordProfile.value)
        assertSame(AppSettings.discordSignIn.value, profile.signIn)
        assertEquals("bob", profile.username)
        assertEquals("Bob", profile.name)
        assertEquals(bob.avatar, profile.avatar)

        host.discordToken = "fixture-three"
        AppSettings.reload()
        assertNull(AppSettings.discordProfile.value)
    }

    private fun init(): AppSettingsHost {
        val store = MapSettings()
        val host = object : AppSettingsHost() {
            override fun dumpPrefs(): Map<String, Any?> = store.keys.associateWith {
                runCatching { store.getBooleanOrNull(it) }.getOrNull()
                    ?: runCatching { store.getStringOrNull(it) }.getOrNull()
            }

            override fun replacePrefs(values: Map<String, Any?>) {
                store.clear()
                for ((key, value) in values) {
                    when (value) {
                        is Boolean -> store.putBoolean(key, value)
                        is String -> store.putString(key, value)
                    }
                }
            }
        }
        AppSettings.init(store, host)
        return host
    }
}
