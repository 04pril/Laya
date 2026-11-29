package com.music.laya.proxy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.music.laya.data.AppProxyKind
import com.music.laya.data.AppProxyRoute
import com.music.laya.data.Http
import com.music.laya.ui.androidText
import com.music.laya.ui.screens.SettingsGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Ported from BitChord WG: which route this process is really using, and a test of it.
 * Laya freezes the route at process start, so the test always checks the running route,
 * not the editor's unsaved choice.
 */
@Composable
internal fun ConnectionStatusSection(saved: AppProxyRoute) {
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var testText by remember { mutableStateOf<String?>(null) }
    var testFailed by remember { mutableStateOf(false) }

    val route = Http.configuredRoute
    val wgSelectedAtStart = AppWireGuard.isReady || AppWireGuard.isBlocked
    val runningKind = if (wgSelectedAtStart) AppProxyKind.WIREGUARD_LOCAL else route.kind
    val runningPrint = WireGuardProfileInfo.runningFingerprint
    val savedPrint = rememberSavedFingerprint(saved.kind)
    val status = when {
        AppWireGuard.isReady && savedPrint != null && runningPrint != null && savedPrint != runningPrint ->
            androidText("이전 WireGuard 프로필로 연결 중 — 새 프로필은 다시 열면 적용", "Connected through the previous WireGuard profile — reopen to use the new one")
        AppWireGuard.isReady -> androidText("WireGuard로 연결 중", "Connected through WireGuard")
        AppWireGuard.isBlocked -> androidText("WireGuard 선택됨, 하지만 작동 안 함 — 앱 통신 차단 중 (직접 연결 안 함)", "WireGuard selected but not running — the app is blocked (no direct fallback)")
        route == AppProxyRoute.FAIL_CLOSED -> androidText("저장된 프록시 설정을 읽을 수 없어 통신 차단 중", "Saved proxy settings are unreadable — the app is blocked")
        route.kind == AppProxyKind.DIRECT -> androidText("꺼짐 — 앱이 직접 연결합니다", "Off — the app connects directly")
        else -> androidText("${route.kind.name} 프록시로 연결 중 (${route.host}:${route.port})", "Connected through ${route.kind.name} proxy (${route.host}:${route.port})")
    }
    val pending = saved.kind != runningKind ||
        (saved.kind != AppProxyKind.DIRECT && saved.kind != AppProxyKind.WIREGUARD_LOCAL && saved != route)

    val okText = androidText("정상", "Works")
    val exitText = androidText("출구 IP", "exit IP")
    val failText = androidText("테스트 실패", "Test failed")

    SettingsGroup(header = androidText("현재 적용 상태", "Now in use")) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(status, style = MaterialTheme.typography.titleMedium)
            if (pending) {
                Text(
                    androidText("저장된 설정이 지금 적용된 것과 다릅니다. 저장하고 다시 열면 적용됩니다.", "The saved settings differ from the running ones. Save and reopen to apply them."),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = {
                    testing = true; testText = null
                    scope.launch {
                        val result = WireGuardProfileInfo.testRunningRoute()
                        testing = false
                        result.fold(
                            onSuccess = { r ->
                                val country = if (r.country.isBlank()) "?" else
                                    Locale("", r.country).getDisplayCountry(Locale.getDefault()) + " (" + r.country + ")"
                                testText = "$okText · $exitText ${r.ip.ifBlank { "?" }} · $country · ${r.millis} ms"
                                testFailed = false
                            },
                            onFailure = { e ->
                                testText = "$failText: ${e.message ?: e.javaClass.simpleName}"
                                testFailed = true
                            },
                        )
                    }
                },
                enabled = !testing,
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) { Text(if (testing) androidText("테스트 중…", "Testing…") else androidText("연결 테스트", "Test connection")) }
            testText?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (testFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun rememberSavedFingerprint(savedKind: AppProxyKind): String? {
    if (savedKind != AppProxyKind.WIREGUARD_LOCAL) return null
    val context = LocalContext.current
    var print by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        print = withContext(Dispatchers.IO) { WireGuardProfileInfo.summary(context)?.fingerprint }
    }
    return print
}

/** Stored WireGuard profile: name, server, address, DNS, import time, fingerprint. Never keys. */
@Composable
internal fun WireGuardProfileCard(profileInstalled: Boolean) {
    val context = LocalContext.current
    var summary by remember { mutableStateOf<WireGuardProfileInfo.Summary?>(null) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(profileInstalled) {
        summary = withContext(Dispatchers.IO) { WireGuardProfileInfo.summary(context) }
        loaded = true
    }
    SettingsGroup(header = androidText("저장된 프로필", "Stored profile")) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val sum = summary
            when {
                !profileInstalled -> Text(androidText("저장된 .conf가 없습니다.", "No .conf saved."))
                !loaded -> Text("…")
                sum == null -> Text(androidText("저장된 프로필을 읽을 수 없습니다. .conf를 다시 가져오세요.", "The stored profile can't be read. Import the .conf again."))
                else -> {
                    Text(sum.name ?: androidText("WireGuard 프로필", "WireGuard profile"), style = MaterialTheme.typography.titleMedium)
                    ProfileLine(androidText("서버", "Server"), sum.endpoint)
                    ProfileLine(androidText("주소", "Address"), sum.addresses)
                    ProfileLine("DNS", sum.dns)
                    if (sum.importedAt > 0) {
                        ProfileLine(
                            androidText("가져온 시각", "Imported"),
                            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(sum.importedAt)),
                        )
                    }
                    ProfileLine(androidText("지문", "Fingerprint"), sum.fingerprint)
                }
            }
        }
    }
}

@Composable
private fun ProfileLine(label: String, value: String?) {
    if (value.isNullOrBlank()) return
    Text(
        "$label  $value",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
