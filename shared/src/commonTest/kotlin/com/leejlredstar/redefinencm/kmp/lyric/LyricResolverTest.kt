package com.leejlredstar.redefinencm.kmp.lyric

import com.leejlredstar.redefinencm.kmp.data.provider.ProviderItemId
import com.leejlredstar.redefinencm.kmp.data.provider.ProviderLyric

import com.leejlredstar.redefinencm.kmp.data.api.dto.Lyric
import com.leejlredstar.redefinencm.kmp.data.api.dto.LyricLrc
import com.leejlredstar.amll.compose.lyric.LyricParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class LyricResolverTest {
    @Test
    fun preferredSourceCanReplaceAnEqualPrecisionRetainedFallback() = runTest {
        val preferred = found(LyricSource.AMLL_TTML, LyricCapabilityLevel.LINE_SYNCED)
        val fallback = found(LyricSource.NCM_BACKEND, LyricCapabilityLevel.LINE_SYNCED)
        var available = false
        val resolver = LyricResolver(listOf(
            object : LyricSourceProvider {
                override val source = LyricSource.AMLL_TTML
                override fun load(query: LyricQuery): Flow<LyricProviderResult> =
                    flowOf(if (available) preferred else LyricProviderResult.NoMatch)
            },
            fakeProvider(LyricSource.NCM_BACKEND, mutableListOf(), fallback),
        ))
        val query = LyricQuery(songId = 1)
        val mode = LyricSourceMode.TTML_PREFERRED
        assertEquals(LyricResolution.Found(fallback.document), resolver.resolveLatest(query, mode))
        available = true
        assertEquals(LyricResolution.Found(preferred.document), resolver.resolveLatest(query, mode))
        assertEquals(LyricResolution.Found(preferred.document), resolver.cachedResolution(query, mode))
    }

    @Test
    fun revokedTtmlInFlightCannotBecomeAnEmittedOrCachedCandidate() = runTest {
        val gate = LyricSourceModeGate()
        gate.completeInitialLoad(LyricSourceMode.TTML_PREFERRED)
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val calls = mutableListOf<LyricSource>()
        val fallback = found(LyricSource.NCM_BACKEND)
        val resolver = LyricResolver(
            providers = listOf(
                object : LyricSourceProvider {
                    override val source = LyricSource.AMLL_TTML
                    override fun load(query: LyricQuery): Flow<LyricProviderResult> = flow {
                        calls += source
                        entered.complete(Unit)
                        finish.await()
                        emit(found(source, LyricCapabilityLevel.TTML_FULL))
                    }
                },
                fakeProvider(LyricSource.NCM_BACKEND, calls, fallback),
            ),
            allows = gate::allows,
        )
        val query = LyricQuery(songId = 1)
        val result = async { resolver.resolveLatest(query, LyricSourceMode.TTML_PREFERRED) }
        entered.await()
        gate.update(LyricSourceMode.BACKEND_ONLY)
        finish.complete(Unit)
        assertEquals(LyricResolution.Found(fallback.document), result.await())
        assertEquals(LyricResolution.Found(fallback.document), resolver.cachedResolution(query, LyricSourceMode.TTML_PREFERRED))
        assertEquals(listOf(LyricSource.AMLL_TTML, LyricSource.NCM_BACKEND), calls)
    }

    @Test
    fun ttmlPreferredFallsBackToBackendOnNoMatch() = runTest {
        val calls = mutableListOf<LyricSource>()
        val resolver = LyricResolver(
            listOf(
                fakeProvider(LyricSource.AMLL_TTML, calls, LyricProviderResult.NoMatch),
                fakeProvider(LyricSource.NCM_BACKEND, calls, found(LyricSource.NCM_BACKEND)),
            ),
        )

        val results = mutableListOf<LyricResolution>()
        resolver.resolve(LyricQuery(songId = 1), LyricSourceMode.TTML_PREFERRED)
            .collect(results::add)

        assertEquals(
            listOf(LyricSource.AMLL_TTML, LyricSource.NCM_BACKEND),
            calls,
        )
        assertEquals(LyricSource.NCM_BACKEND, assertIs<LyricResolution.Found>(results.single()).document.source)
    }

    @Test
    fun onlyModeNeverTouchesOtherProvider() = runTest {
        val calls = mutableListOf<LyricSource>()
        val resolver = LyricResolver(
            listOf(
                fakeProvider(LyricSource.AMLL_TTML, calls, LyricProviderResult.NoMatch),
                fakeProvider(LyricSource.NCM_BACKEND, calls, found(LyricSource.NCM_BACKEND)),
            ),
        )

        val results = mutableListOf<LyricResolution>()
        resolver.resolve(LyricQuery(songId = 1), LyricSourceMode.TTML_ONLY)
            .collect(results::add)

        assertEquals(listOf(LyricSource.AMLL_TTML), calls)
        assertIs<LyricResolution.Empty>(results.single())
    }

    @Test
    fun firstFoundSourceShortCircuitsFallback() = runTest {
        val calls = mutableListOf<LyricSource>()
        val resolver = LyricResolver(
            listOf(
                fakeProvider(LyricSource.AMLL_TTML, calls, found(LyricSource.AMLL_TTML)),
                fakeProvider(LyricSource.NCM_BACKEND, calls, found(LyricSource.NCM_BACKEND)),
            ),
        )

        val results = mutableListOf<LyricResolution>()
        resolver.resolve(LyricQuery(songId = 1), LyricSourceMode.TTML_PREFERRED)
            .collect(results::add)

        assertEquals(listOf(LyricSource.AMLL_TTML), calls)
        assertEquals(LyricSource.AMLL_TTML, assertIs<LyricResolution.Found>(results.single()).document.source)
    }

    @Test
    fun matchingLocalSourceStillRefreshesFromItsUpstreamProvider() = runTest {
        val providerCalls = mutableListOf<LyricSource>()
        val localCalls = mutableListOf<LyricSource>()
        val localDocument = found(LyricSource.NCM_BACKEND).document
        val resolver = LyricResolver(
            providers = listOf(
                fakeProvider(
                    LyricSource.NCM_BACKEND,
                    providerCalls,
                    found(LyricSource.NCM_BACKEND),
                ),
            ),
            localLyricLoader = { _, source ->
                localCalls += source
                localDocument.takeIf { source == LyricSource.NCM_BACKEND }
            },
        )

        val result = resolver.resolveLatest(
            LyricQuery(songId = 1),
            LyricSourceMode.BACKEND_ONLY,
            preferLocal = true,
        )

        // Cache-then-network: the on-disk copy is shown first, and the resolver must still
        // consult the upstream source so a better version can replace it.
        assertEquals(listOf(LyricSource.NCM_BACKEND), localCalls)
        assertEquals(listOf(LyricSource.NCM_BACKEND), providerCalls)
        assertEquals(
            LyricSource.NCM_BACKEND,
            assertIs<LyricResolution.Found>(result).document.source,
        )
    }

    @Test
    fun localLyricSurvivesWhenTheUpstreamRefreshFindsNothing() = runTest {
        val localDocument = found(LyricSource.NCM_BACKEND).document
        val resolver = LyricResolver(
            providers = listOf(
                object : LyricSourceProvider {
                    override val source = LyricSource.NCM_BACKEND
                    override fun load(query: LyricQuery) =
                        flowOf<LyricProviderResult>(LyricProviderResult.NoMatch)
                },
            ),
            localLyricLoader = { _, source ->
                localDocument.takeIf { source == LyricSource.NCM_BACKEND }
            },
        )

        val result = resolver.resolveLatest(
            LyricQuery(songId = 1),
            LyricSourceMode.BACKEND_ONLY,
            preferLocal = true,
        )

        // The refresh missing must not downgrade the already-displayed disk copy to Empty.
        assertEquals(
            LyricSource.NCM_BACKEND,
            assertIs<LyricResolution.Found>(result).document.source,
        )
    }

    @Test
    fun upstreamUpgradeReplacesALowerRankedLocalDocument() = runTest {
        val resolver = LyricResolver(
            providers = listOf(
                fakeProvider(
                    LyricSource.NCM_BACKEND,
                    mutableListOf(),
                    found(LyricSource.NCM_BACKEND, LyricCapabilityLevel.NCM_YRC),
                ),
            ),
            localLyricLoader = { _, source ->
                found(LyricSource.NCM_BACKEND, LyricCapabilityLevel.LINE_SYNCED)
                    .document
                    .takeIf { source == LyricSource.NCM_BACKEND }
            },
        )

        val result = resolver.resolveLatest(
            LyricQuery(songId = 1),
            LyricSourceMode.BACKEND_ONLY,
            preferLocal = true,
        )

        assertEquals(
            LyricCapabilityLevel.NCM_YRC,
            assertIs<LyricResolution.Found>(result).document.capabilityLevel,
        )
    }

    @Test
    fun localUntimedTextStillChecksTheSameSourceForTimedLyrics() = runTest {
        val providerCalls = mutableListOf<LyricSource>()
        val resolver = LyricResolver(
            providers = listOf(
                fakeProvider(
                    LyricSource.NCM_BACKEND,
                    providerCalls,
                    found(LyricSource.NCM_BACKEND),
                ),
            ),
            localLyricLoader = { _, source ->
                untimed(source).takeIf { source == LyricSource.NCM_BACKEND }
            },
        )

        val result = resolver.resolveLatest(
            LyricQuery(songId = 1),
            LyricSourceMode.BACKEND_ONLY,
            preferLocal = true,
        )

        assertEquals(listOf(LyricSource.NCM_BACKEND), providerCalls)
        assertEquals(
            LyricCapabilityLevel.LINE_SYNCED,
            assertIs<LyricResolution.Found>(result).document.capabilityLevel,
        )
    }

    @Test
    fun onlyModeDoesNotReadLocalLyricsFromTheOtherSource() = runTest {
        val localCalls = mutableListOf<LyricSource>()
        val resolver = LyricResolver(
            providers = listOf(
                object : LyricSourceProvider {
                    override val source = LyricSource.AMLL_TTML
                    override fun load(query: LyricQuery) =
                        flowOf(LyricProviderResult.NoMatch)
                },
            ),
            localLyricLoader = { _, source ->
                localCalls += source
                found(LyricSource.NCM_BACKEND).document
                    .takeIf { source == LyricSource.NCM_BACKEND }
            },
        )

        val result = resolver.resolveLatest(
            LyricQuery(songId = 1),
            LyricSourceMode.TTML_ONLY,
            preferLocal = true,
        )

        assertEquals(listOf(LyricSource.AMLL_TTML), localCalls)
        assertIs<LyricResolution.Empty>(result)
    }

    @Test
    fun upstreamRefreshDoesNotReadExistingLocalSidecar() = runTest {
        var localRead = false
        val providerCalls = mutableListOf<LyricSource>()
        val resolver = LyricResolver(
            providers = listOf(
                fakeProvider(
                    LyricSource.NCM_BACKEND,
                    providerCalls,
                    found(LyricSource.NCM_BACKEND),
                ),
            ),
            localLyricLoader = { _, _ ->
                localRead = true
                found(LyricSource.NCM_BACKEND).document
            },
        )

        val result = resolver.resolveLatest(
            LyricQuery(songId = 1),
            LyricSourceMode.BACKEND_ONLY,
            preferLocal = false,
        )

        assertEquals(false, localRead)
        assertEquals(listOf(LyricSource.NCM_BACKEND), providerCalls)
        assertIs<LyricResolution.Found>(result)
    }

    @Test
    fun transientFailureIsReportedWhenNoFallbackFindsLyrics() = runTest {
        val resolver = LyricResolver(
            listOf(
                object : LyricSourceProvider {
                    override val source = LyricSource.AMLL_TTML
                    override fun load(query: LyricQuery) =
                        flowOf(LyricProviderResult.Unavailable("TTML unavailable"))
                },
                object : LyricSourceProvider {
                    override val source = LyricSource.NCM_BACKEND
                    override fun load(query: LyricQuery) =
                        flowOf(LyricProviderResult.NoMatch)
                },
            ),
        )

        val results = mutableListOf<LyricResolution>()
        resolver.resolve(LyricQuery(songId = 1), LyricSourceMode.TTML_PREFERRED)
            .collect(results::add)

        assertEquals("TTML unavailable", assertIs<LyricResolution.Error>(results.single()).message)
    }

    @Test
    fun cancellationIsNeverConvertedToFallback() = runTest {
        val resolver = LyricResolver(
            listOf(
                object : LyricSourceProvider {
                    override val source = LyricSource.AMLL_TTML
                    override fun load(query: LyricQuery): Flow<LyricProviderResult> = flow {
                        throw CancellationException("track changed")
                    }
                },
            ),
        )

        assertFailsWith<CancellationException> {
            resolver.resolve(LyricQuery(songId = 1), LyricSourceMode.TTML_ONLY).collect { }
        }
    }

    @Test
    fun backendRetriesOnlyWhenFlowEmitsNothing() = runTest {
        var calls = 0
        val provider = BackendLyricProvider(
            lyricFlow = {
                calls += 1
                if (calls < 4) flow<Lyric?> { } else flowOf(
                    Lyric(lrc = LyricLrc(lyric = "[00:00.00]line")),
                )
            },
            retryDelayMillis = 0,
        )

        val results = mutableListOf<LyricProviderResult>()
        provider.load(LyricQuery(songId = 1)).collect(results::add)

        assertEquals(4, calls)
        assertIs<LyricProviderResult.Found>(results.single())
    }

    @Test
    fun anotherProvidersTrackReadsThatProvidersLyricsAndNeverNetEases() = runTest {
        var neteaseCalls = 0
        val asked = mutableListOf<ProviderItemId>()
        val provider = BackendLyricProvider(
            lyricFlow = {
                neteaseCalls += 1
                flowOf(Lyric())
            },
            retryDelayMillis = 0,
            foreignLyric = { id ->
                asked += id
                Result.success(
                    ProviderLyric(
                        plain = "[00:01.00]一句",
                        wordByWord = "[1000,2000](1000,1000,0)一(2000,1000,0)句",
                    ),
                )
            },
        )

        val results = mutableListOf<LyricProviderResult>()
        provider.load(LyricQuery(itemId = ProviderItemId.qq("0039MnYb0qxYhV"))).collect(results::add)

        assertEquals(0, neteaseCalls)
        assertEquals(listOf(ProviderItemId.qq("0039MnYb0qxYhV")), asked)
        val found = assertIs<LyricProviderResult.Found>(results.single())
        assertEquals(LyricCapabilityLevel.NCM_YRC, found.document.capabilityLevel)
        assertEquals("provider:qq", found.document.endpoint)
        assertEquals("qq:0039MnYb0qxYhV", found.document.providerItemId)
    }

    @Test
    fun anotherProvidersBackendNotAnsweringIsNotReportedAsNoLyrics() = runTest {
        val provider = BackendLyricProvider(
            lyricFlow = { flowOf(Lyric()) },
            retryDelayMillis = 0,
            foreignLyric = { Result.failure(IllegalStateException("QQ音乐歌词请求失败")) },
        )

        val results = mutableListOf<LyricProviderResult>()
        provider.load(LyricQuery(itemId = ProviderItemId.qq("m"))).collect(results::add)

        assertEquals(LyricProviderResult.Unavailable("QQ音乐歌词请求失败"), results.single())
    }

    @Test
    fun backendDoesNotRetryAnExplicitNoMatch() = runTest {
        var calls = 0
        val provider = BackendLyricProvider(
            lyricFlow = {
                calls += 1
                flowOf(Lyric())
            },
            retryDelayMillis = 0,
        )

        val results = mutableListOf<LyricProviderResult>()
        provider.load(LyricQuery(songId = 1)).collect(results::add)

        assertEquals(1, calls)
        assertIs<LyricProviderResult.NoMatch>(results.single())
    }

    @Test
    fun backendCapabilityUsesTheRepresentationThatActuallyParsed() {
        val query = LyricQuery(songId = 1, durationMs = 5_000)
        val validYrc = backendLyricDocument(
            query = query,
            lrcText = "[00:00.00]閫愬瓧姝岃瘝",
            yrcText = "[0,1000](0,500,0)閫愬瓧",
            translatedText = "",
            romanText = "",
        )
        val invalidYrcWithLineFallback = backendLyricDocument(
            query = query,
            lrcText = "[00:00.00]閫愯姝岃瘝",
            yrcText = "invalid yrc payload",
            translatedText = "",
            romanText = "",
        )
        val lineOnly = backendLyricDocument(
            query = query,
            lrcText = "[00:00.00]鏅€氶€愯",
            yrcText = "",
            translatedText = "",
            romanText = "",
        )

        assertEquals(LyricCapabilityLevel.NCM_YRC, validYrc?.capabilityLevel)
        assertEquals(LyricCapabilityLevel.LINE_SYNCED, invalidYrcWithLineFallback?.capabilityLevel)
        assertEquals("invalid yrc payload", invalidYrcWithLineFallback?.rawWordLyric)
        assertEquals(LyricCapabilityLevel.LINE_SYNCED, lineOnly?.capabilityLevel)
    }

    @Test
    fun backendPlainTextIsUntimedButSupplementOnlyIsNotPrimaryLyrics() {
        val query = LyricQuery(songId = 1)
        val plain = backendLyricDocument(
            query = query,
            lrcText = "[ar:artist]\nfirst plain\nsecond plain",
            yrcText = "",
            translatedText = "",
            romanText = "",
        )
        val supplementOnly = backendLyricDocument(
            query = query,
            lrcText = "",
            yrcText = "",
            translatedText = "[00:00.00]translation",
            romanText = "[00:00.00]romanization",
        )

        assertEquals(LyricCapabilityLevel.UNSYNCED, plain?.capabilityLevel)
        assertEquals(listOf("first plain", "second plain"), plain?.untimedLines)
        assertNull(supplementOnly)
    }

    /**
     * A source counts as found only with a primary timed line (AGENTS.md). Background-only lines
     * stay visible as untimed text, which does not stop the resolver trying a later source.
     */
    @Test
    fun backgroundOnlyBackendLyricsAreNotTimedLyrics() {
        val query = LyricQuery(songId = 1, durationMs = 5_000)
        val backgroundOnly = backendLyricDocument(
            query = query,
            lrcText = "[00:00.00](instrumental)",
            yrcText = "",
            translatedText = "",
            romanText = "",
        )
        val blankWordsWithLines = backendLyricDocument(
            query = query,
            lrcText = "[00:00.00]line text",
            yrcText = "[0,1000](0,500,0) ",
            translatedText = "",
            romanText = "",
        )

        assertEquals(LyricCapabilityLevel.UNSYNCED, backgroundOnly?.capabilityLevel)
        assertEquals(listOf("(instrumental)"), backgroundOnly?.untimedLines)
        assertEquals(LyricCapabilityLevel.LINE_SYNCED, blankWordsWithLines?.capabilityLevel)
    }

    @Test
    fun untimedCandidateDoesNotBlockALaterTimedSource() = runTest {
        val calls = mutableListOf<LyricSource>()
        val resolver = LyricResolver(
            listOf(
                fakeProvider(
                    LyricSource.NCM_BACKEND,
                    calls,
                    LyricProviderResult.Untimed(untimed(LyricSource.NCM_BACKEND)),
                ),
                fakeProvider(
                    LyricSource.AMLL_TTML,
                    calls,
                    found(LyricSource.AMLL_TTML),
                ),
            ),
        )

        val result = resolver.resolveLatest(
            LyricQuery(songId = 1),
            LyricSourceMode.BACKEND_PREFERRED,
        )

        assertEquals(
            listOf(LyricSource.NCM_BACKEND, LyricSource.AMLL_TTML),
            calls,
        )
        assertEquals(
            LyricSource.AMLL_TTML,
            assertIs<LyricResolution.Found>(result).document.source,
        )
    }

    @Test
    fun resolverReturnsUntimedOnlyAfterAllowedSourcesAreExhausted() = runTest {
        val calls = mutableListOf<LyricSource>()
        val resolver = LyricResolver(
            listOf(
                fakeProvider(
                    LyricSource.NCM_BACKEND,
                    calls,
                    LyricProviderResult.Untimed(untimed(LyricSource.NCM_BACKEND)),
                ),
            ),
        )

        val result = resolver.resolveLatest(
            LyricQuery(songId = 1),
            LyricSourceMode.BACKEND_ONLY,
        )

        assertEquals(listOf(LyricSource.NCM_BACKEND), calls)
        assertEquals(
            LyricCapabilityLevel.UNSYNCED,
            assertIs<LyricResolution.Untimed>(result).document.capabilityLevel,
        )
    }

    @Test
    fun memoryCacheIsScopedByModeLocalPreferenceAndDuration() = runTest {
        val resolver = LyricResolver(
            listOf(
                object : LyricSourceProvider {
                    override val source = LyricSource.NCM_BACKEND
                    override fun load(query: LyricQuery) =
                        flowOf(found(LyricSource.NCM_BACKEND))
                },
            ),
        )
        val query = LyricQuery(songId = 42, durationMs = 10_000)

        resolver.resolveLatest(query, LyricSourceMode.BACKEND_ONLY)

        assertIs<LyricResolution.Found>(
            resolver.cachedResolution(query, LyricSourceMode.BACKEND_ONLY),
        )
        assertNull(
            resolver.cachedResolution(query, LyricSourceMode.TTML_PREFERRED),
        )
        assertNull(
            resolver.cachedResolution(
                query,
                LyricSourceMode.BACKEND_ONLY,
                preferLocal = true,
            ),
        )
        assertNull(
            resolver.cachedResolution(
                query.copy(durationMs = 20_000),
                LyricSourceMode.BACKEND_ONLY,
            ),
        )
    }

    @Test
    fun cachedContentSurvivesARefreshFailureWithoutEmittingAnError() = runTest {
        var firstLoad = true
        val resolver = LyricResolver(
            listOf(
                object : LyricSourceProvider {
                    override val source = LyricSource.NCM_BACKEND
                    override fun load(query: LyricQuery): Flow<LyricProviderResult> =
                        if (firstLoad) {
                            firstLoad = false
                            flowOf(found(LyricSource.NCM_BACKEND))
                        } else {
                            flowOf(LyricProviderResult.Unavailable("offline"))
                        }
                },
            ),
        )
        val query = LyricQuery(songId = 7, durationMs = 5_000)
        resolver.resolveLatest(query, LyricSourceMode.BACKEND_ONLY)

        val refreshed = mutableListOf<LyricResolution>()
        resolver.resolve(query, LyricSourceMode.BACKEND_ONLY).collect(refreshed::add)

        assertEquals(1, refreshed.size)
        assertIs<LyricResolution.Found>(refreshed.single())
    }

    @Test
    fun emptyResultIsNotKeptInMemory() = runTest {
        val resolver = LyricResolver(
            listOf(
                object : LyricSourceProvider {
                    override val source = LyricSource.NCM_BACKEND
                    override fun load(query: LyricQuery) =
                        flowOf(LyricProviderResult.NoMatch)
                },
            ),
        )
        val query = LyricQuery(songId = 9)

        assertIs<LyricResolution.Empty>(
            resolver.resolveLatest(query, LyricSourceMode.BACKEND_ONLY),
        )
        assertNull(resolver.cachedResolution(query, LyricSourceMode.BACKEND_ONLY))
    }


    @Test
    fun neteaseBackendResolvesColonCentisecondsWithoutRewritingRawLyrics() = runTest {
        // NetEase track 3313253205 (/lyric/new): JSON credits then colon-centisecond LRC.
        val lrc = """
            {"t":0,"c":[{"tx":"credit"}]}
            [00:07:60]first
            [00:12:29]second
            [01:00:05]later
            [02:12:05]last
        """.trimIndent()
        val translation = "[00:07:60]translated first\n[01:00:05]translated later"
        val romanization = "[00:07.600]reading first\n[01:00:05]reading later"
        val provider = BackendLyricProvider(
            lyricFlow = {
                flowOf(
                    Lyric(
                        lrc = LyricLrc(lyric = lrc),
                        tlyric = LyricLrc(lyric = translation),
                        romalrc = LyricLrc(lyric = romanization),
                    ),
                )
            },
        )
        val query = LyricQuery(songId = 3_313_253_205L, durationMs = 141_871L)
        val result = LyricResolver(listOf(provider)).resolveLatest(query, LyricSourceMode.BACKEND_ONLY)
        val document = assertIs<LyricResolution.Found>(result).document

        assertEquals(LyricCapabilityLevel.LINE_SYNCED, document.capabilityLevel)
        assertEquals(listOf(7_600L, 12_290L, 60_050L, 132_050L), document.lines.map { it.startTimeMs })
        assertEquals(listOf(12_290L, 60_050L, 132_050L, 141_871L), document.lines.map { it.endTimeMs })
        assertEquals(141_871L, document.lines.last().words.single().endTimeMs)
        assertEquals(listOf("translated first", "", "translated later", ""), document.lines.map { it.translatedLyric })
        assertEquals(listOf("reading first", "", "reading later", ""), document.lines.map { it.romanLyric })
        assertEquals(lrc, document.rawLineLyric)
        assertEquals(translation, document.rawTranslatedLyric)
        assertEquals(romanization, document.rawRomanLyric)
    }

    @Test
    fun backendLrcKeepsSameTimestampMainAndBackgroundLinesInSourceOrder() = runTest {
        val provider = BackendLyricProvider(
            lyricFlow = {
                flowOf(
                    Lyric(
                        lrc = LyricLrc(
                            lyric = """
                            [00:01.000]main
                            [00:01.000](echo)
                            [00:03.000]next
                            """.trimIndent(),
                        ),
                    ),
                )
            },
            retryDelayMillis = 0,
        )

        val results = mutableListOf<LyricProviderResult>()
        provider.load(
            LyricQuery(
                songId = 1,
                durationMs = 5_000L,
            ),
        ).collect(results::add)

        val document = assertIs<LyricProviderResult.Found>(results.single()).document
        assertEquals(listOf("main", "echo", "next"), document.lines.map { it.text })
        assertEquals(listOf(false, true, false), document.lines.map { it.isBackground })
        assertEquals(listOf(1_000L, 1_000L, 3_000L), document.lines.map { it.startTimeMs })
        assertEquals(5_000L, document.lines.last().endTimeMs)
        assertEquals(5_000L, document.lines.last().exactEndTimeMs.toLong())
        assertEquals(5_000L, document.lines.last().words.last().endTimeMs)
    }

    private fun fakeProvider(
        source: LyricSource,
        calls: MutableList<LyricSource>,
        result: LyricProviderResult,
    ): LyricSourceProvider = object : LyricSourceProvider {
        override val source = source
        override fun load(query: LyricQuery): Flow<LyricProviderResult> = flow {
            calls += source
            emit(result)
        }
    }

    private fun found(
        source: LyricSource,
        capabilityLevel: LyricCapabilityLevel = if (source == LyricSource.AMLL_TTML) {
            LyricCapabilityLevel.TTML_FULL
        } else {
            LyricCapabilityLevel.LINE_SYNCED
        },
    ): LyricProviderResult.Found =
        LyricProviderResult.Found(
            LyricDocument(
                source = source,
                capabilityLevel = capabilityLevel,
                lines = listOf(
                    LyricParser.WordLine(
                        startTimeMs = 0,
                        endTimeMs = 1_000,
                        words = listOf(LyricParser.Word(0, 1_000, "line")),
                    ),
                ),
            ),
        )

    private fun untimed(source: LyricSource): LyricDocument = LyricDocument(
        source = source,
        capabilityLevel = LyricCapabilityLevel.UNSYNCED,
        lines = emptyList(),
        untimedLines = listOf("plain line"),
        rawLineLyric = "plain line",
    )
}
