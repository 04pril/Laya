# Android / iOS beta parity

Reference: local `feat/upstream-1.9.7` at `037f60e9` (iOS YouTube-mode betas through beta 47), including the upstream 1.9.7 integration. The old checkout was `f995c44b`; it predates regular YouTube, the new Home and the reorganized settings. This checkout was fast-forwarded to the reference before the Android integration. Other worktrees and their uncommitted iOS work were left intact.

## Feature audit

| Area | Android implementation |
| --- | --- |
| Home | Same shared Home screen, dials, cards, chips, Speed Dial, My Playlist ordering, pinning, grid styles and section editing as the reference. Region-blocked / empty lists settle instead of leaving an endless skeleton. Direct playback restores local recent tracks when Music is unavailable. |
| Settings | Same shared category order: Sources & connection, Playback, Player, Home, Theme & app, Storage, Your data, Advanced. Playback route and proxy scope now work on Android. Android hardware, watch and lock-screen settings remain available. |
| Launch | Same `ColdStartSplash`, icon-matched logo, bobbing, iris and reduced-motion fade. Waits for Home readiness with the reference's bounded timeout. |
| Navigation | iOS spring, page push/pop, previous-page parallax, tab slides, Search rise/drop, page scroll preservation. Android predictive Back and a left-edge drag use the same motion. Repeated release visits have independent page keys. |
| Regular YouTube | Port of the reference's public search, guest playback, current-release / near-match recovery, persisted recording aliases and prepared URL reuse. Used by playback, cache/prefetch and downloads through the stream resolver. |
| Search | YouTube Music / Library / Addons / YouTube. Regular mode defaults to YouTube; captured source identities, stale-response guards and source-specific cache keys prevent cross-source answers. Public search uses the reference's unfiltered view without Music history or typeahead. Search focus waits for its entrance to finish. |
| Library | Direct YouTube playlists, saved playlist merging and continuation traversal. Liked music merges Music catalogue and music-only lists, with a filtered liked-videos fallback and recording deduplication. Cookies remain in the encrypted per-account store and cannot be taken from a different login. |
| Playback route | Music or regular YouTube with enabled addons; regular YouTube is the new-install beta default. Explore and Radio follow the iOS visibility rule. Autoplay continues to obtain related lists through the catalogue route. |
| Proxy | Off / Lists only / Everything are saved separately from the playback mode. Catalogue Ktor clients and media/URL-resolution clients have separate frozen routes. WebView login explicitly applies the selected proxy. Changing the scope requires a process restart. |
| Connection setup | Same in-place onboarding step and Settings overlay: scope choice, WireGuard file/clipboard import, apply/reopen, direct connection and advanced HTTP/HTTPS/SOCKS5 settings. |
| Lossless | Shared source ordering/search, first-note and late upgrades, session renewal at app foreground, automatic renewal before expiry, reminder notifications, manual recovery and authentication-loss handling from the reference. |
| Player | Shared phone/tablet layouts, lyrics, queue multi-selection, undo, cover transition, Best Part and output UI. Android footer spacing follows the iOS reference while respecting Android's navigation inset. Regular YouTube opens the public artist channel and skips Music-only metadata, version switching, rating, radio-menu and lyric-provider requests. |
| Lyrics / sharing | Shared lyrics fixes, translation/romanization carry-over and source controls; native Android image/video sharing and Canvas from the integration. |
| Downloads / cache | Source-aware downloads, Tidal FLAC, cached playback, explicit cache clearing and automatic cache policies from the integration. |
| Extras | Shared AI-song filter, Home personalization, history removal, reverb/equalizer, Replay, recognition, Listen Together, Cast, colored WidgetPod widgets and alternate icons. Android's native implementations are retained. |
| Language | Added the missing Korean strings for the integrated mobile features. |
| Updates | Checks `04pril/Laya` stable releases and requires an uploaded phone/TV APK matching the device. iOS-only releases, another ABI and prereleases do not trigger an Android installation prompt. |

Apple-only surfaces (CarPlay, App Groups, WidgetKit, Dynamic Island, iOS host signing) retain their Android equivalents where applicable: Android Auto, launcher widgets, Media3 notification/lock screen, AndroidKeyStore. They are not replaced by mock Apple APIs.

## Validation

Build and regression commands:

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
ANDROID_HOME="$HOME/Library/Android/sdk" \
./gradlew :app:assembleProdDebug :app:testProdDebugUnitTest :shared:jvmTest :sharedUi:jvmTest -PlayaLocalAbi=arm64-v8a
```

`AppProxyScopeTest` makes real local HTTP requests to separate proxy and origin servers for all three scopes. `AppNavigatorTest` checks route/release interleaving and repeated page identity; `PageMotionTest` checks push/pop and Search transitions. `ZarzSessionRenewalTest` exercises the real renewal state machine with a controlled broker transport: early renewal at app opening, idle renewal in the last hour, avoiding premature/repeated renewal, persistence and retaining a usable session after a transient refusal. The opt-in `RegularYouTubePublicTest` verifies real signed-out search, audio bytes and URL reuse when run with `-e layaLiveYouTube true`; `RegularYouTubePlaybackTest` drives actual Media3 decode, seek and next through PlaybackService.

The optimized APK is checked from a separate process with `scripts/android-release-smoke/run.sh APK emulator-5554`. This requires a signed-out Korean emulator fixture with onboarding complete, JDK 21, Android SDK 37 and the standard local Android test key. It changes the fixture's playback queue. The probe navigates Home → Settings → Sources → Back → Search, selects public YouTube, enters a live query, plays a result and checks seeking/pause/resume through Android's media session. It installs the supplied APK unchanged. A debug-targeted AndroidX instrumentation runner cannot be reused directly against the optimized APK: R8 strips Kotlin runtime methods the debug runner expects.

Final command outcomes and device observations are recorded below after validation. Authenticated private library reads, real WireGuard peer egress, real broker captcha/renewal and physical Bluetooth/Auto/Cast devices require their actual accounts and hardware; source parity and automated coverage alone are not a claim that those have been exercised.

### Verified 2026-12-02

- ARM64 Android debug APK assembly and instrumentation APK assembly passed. Android app JVM suite: 1,137 tests, 0 failures, 1 existing skip. Shared suite: 316 tests, 0 failures. Shared UI suite: 89 tests, 0 failures, including offscreen tablet renders. Total 1,542 tests, 0 failures, 1 skipped. Android TV compilation also passed after the shared phone/TV source changes.
- Android 16 / API 36 ARM64 emulator: all 9 instrumentation tests passed. These cover live public YouTube search/audio bytes/prepared URL reuse under a region-less Korean app locale; actual Media3 playback, seeking and advancing between independently identified queue entries; independent account cookie persistence and legacy migration; queued-song playback route identity; Home → Settings → Sources → Back → Search with glass active; both colored widgets in light/dark mode; actual Chromium CONNECT to the configured proxy; and target TLS inside TLS-to-proxy.
- The final R8-optimized APK separately passed the external UI/media-session check: Home → Settings → Sources → Back → public YouTube search → playing a result → seeking to 10 seconds → pause/resume. Its phone and embedded Wear OS signatures match the previous test releases. Release testing also exposed the inherited upstream update endpoint and ambiguous Music/public-YouTube labels; both are corrected and covered by regression checks.
- Shared iOS Simulator ARM64 Kotlin compile passed after the shared changes.
- Observed the cold-start splash, Korean connection setup, direct connection continuation and the shared Home screen. Captured the current iOS beta's Search screen for reference; shared Home/Settings components and iOS connection-button dimensions/materials are reused rather than independently redesigned.
- Fixed a startup crash inherited from the beta integration: ProcessLifecycleOwner observers must be registered on the main thread, after background initialization. Fixed a RenderNode cycle while moving glass chrome by keeping the chrome outside the backdrop it samples.
- Added Android parity for the iOS convenience page's cache size, manual cleanup and daily/weekly/monthly automatic cleanup. Cache owners perform removal, current audio cache keys and downloads are preserved, and recent temporary files are retained.
- Full-suite failures exposed stale upstream test assumptions: the Android picker deliberately offers Korean/English, and Unicode artist matching now preserves non-Latin scripts. Tests were updated to assert those intended behaviors; Android's system locale declaration was corrected to include Korean.

Not exercised: private account library contents, an actual imported WireGuard peer's external egress, broker captcha/session renewal against a real authorized session, physical Bluetooth/Android Auto/Cast hardware, and every OEM launcher. These are remaining device/account validation limits, not completed manual checks.

## Local artifact

`build/outputs/android-beta-parity/Laya-Android-beta-parity-arm64-debug.apk` is the tested ARM64 debug-signed APK (139,379,294 bytes). SHA-256: `14e3a39b58b87517faee68ddf764284eac16506562d6f70c178822b7b122c411`. The adjacent `SHA256SUMS.txt` records the checksum. This is a local test build, not a published release.

## GitHub Android beta 1

Version `1.9.7-beta.1`, Android version code `50`, tag `android-v1.9.7-beta.1`. The published candidate is an R8-optimized, non-debuggable ARM64 APK with the signed Wear OS build 50 embedded. Its test signing certificate matches the previous Android test 1/2 releases (`cbcb3aff20a30058f8f47a322512cde3d1e60401875d8e2f533c284e7b4e8c83`), so existing testers can update without replacing the signing identity.

Asset: `Laya-1.9.7-beta.1-android-arm64-v8a.apk`, 105,918,917 bytes. SHA-256: `ad2644bfdf8fec4f37d5929e078bc7d2a8bc3fac8bfd3fd7d5f83a0372d3add8`. Its adjacent `.apk.sha256` is attached with the APK. The release is a prerelease and does not replace the stable latest release.
