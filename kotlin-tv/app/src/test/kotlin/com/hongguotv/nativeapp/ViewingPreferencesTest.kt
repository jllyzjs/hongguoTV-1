// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class ViewingPreferencesTest {
    @Test fun preservesLegacySoftwareDecodingAndPrefersAnExplicitMode() {
        assertEquals(VideoDecoderMode.COMPATIBLE_HARDWARE, ViewingPreferences.decode(emptyMap<String, Any>()).videoDecoderMode)
        assertEquals(VideoDecoderMode.SOFTWARE_ONLY, ViewingPreferences.decode(mapOf("forceSoftwareDecoding" to true)).videoDecoderMode)
        assertEquals(VideoDecoderMode.COMPATIBLE_HARDWARE, ViewingPreferences.decode(mapOf("forceSoftwareDecoding" to "true")).videoDecoderMode)
        for (mode in VideoDecoderMode.entries) {
            val saved = mapOf("videoDecoderMode" to mode.name, "forceSoftwareDecoding" to true)
            assertEquals(mode, ViewingPreferences.decode(saved).videoDecoderMode)
        }
        val invalid = mapOf("videoDecoderMode" to "unknown", "forceSoftwareDecoding" to true)
        assertEquals(VideoDecoderMode.SOFTWARE_ONLY, ViewingPreferences.decode(invalid).videoDecoderMode)
    }

    @Test fun crossSeasonAutoplayIsOptInAndPersistsDecodedChoice() {
        assertFalse(ViewingPreferences.decode(emptyMap<String, Any>()).seasonAutoplay)
        assertTrue(ViewingPreferences.decode(mapOf("seasonAutoplay" to true)).seasonAutoplay)
        assertFalse(ViewingPreferences.decode(mapOf("seasonAutoplay" to "true")).seasonAutoplay)
    }

    @Test fun portraitPlaybackIsOptInAndRequiresABooleanChoice() {
        assertFalse(ViewingPreferences.decode(emptyMap<String, Any>()).portraitPlayback)
        assertTrue(ViewingPreferences.decode(mapOf("portraitPlayback" to true)).portraitPlayback)
        assertFalse(ViewingPreferences.decode(mapOf("portraitPlayback" to "true")).portraitPlayback)
    }

    @Test fun playbackInfoOverlayOwnsTheSpeedReadingAndLegacyKeysAreIgnored() {
        // 「播放信息显示」是控制网速读数的唯一开关，默认开启。
        assertTrue(ViewingPreferences.decode(emptyMap<String, Any>()).showPlaybackOverlay)
        assertFalse(ViewingPreferences.decode(mapOf("showPlaybackOverlay" to false)).showPlaybackOverlay)
        // 旧版本存下的 showNetworkSpeed 键已废弃，读到时必须安全忽略，不得影响启动。
        assertTrue(ViewingPreferences.decode(mapOf("showNetworkSpeed" to false)).showPlaybackOverlay)
        assertTrue(ViewingPreferences.decode(mapOf("showNetworkSpeed" to "true")).showPlaybackOverlay)
    }
    @Test fun oldInstallKeepsHomeAndAutoplay() {
        val p = ViewingPreferences.decode(emptyMap<String, Any>())
        assertEquals(0, p.initialTab())
        assertFalse("随心看自动播放 defaults off on TV", p.homeAutoplay)
        assertEquals(1, p.clockMode)
    }
    @Test fun everyNavigationTabCanBeSelectedDirectly() {
        for (tab in 0..8) {
            assertEquals(tab, ViewingPreferences.decode(mapOf("startupTab" to tab)).initialTab())
        }
    }
    @Test fun previousPreviewHistoryChoiceIsPreservedAndRememberChoiceFallsBackHome() {
        assertEquals(4, ViewingPreferences.decode(mapOf("startupPage" to 1)).initialTab())
        assertEquals(0, ViewingPreferences.decode(mapOf("startupPage" to 2, "lastTab" to 3)).initialTab())
        assertEquals(1, ViewingPreferences.decode(mapOf("startupTab" to 1, "startupPage" to 1)).initialTab())
    }
    @Test fun invalidStorageFallsBackWithoutBreakingStartup() {
        val p = ViewingPreferences.decode(mapOf("startupTab" to 9, "clockMode" to -1, "homeAutoplay" to "false"))
        assertEquals(0, p.initialTab())
        assertEquals(1, p.clockMode)
        assertFalse("A non-boolean value falls back to the off default", p.homeAutoplay)
    }
    @Test fun automaticQualityDefaultsOffButPreservesAnExplicitChoice() {
        assertFalse(ViewingPreferences.decode(emptyMap<String, Any>()).autoQualityDowngrade)
        assertFalse(ViewingPreferences.decode(mapOf("autoQualityDowngrade" to "true")).autoQualityDowngrade)
        assertTrue(ViewingPreferences.decode(mapOf("autoQualityDowngrade" to true)).autoQualityDowngrade)
        assertFalse(ViewingPreferences.decode(mapOf("autoQualityDowngrade" to false)).autoQualityDowngrade)
    }
    @Test fun playbackOverlayIsOnByDefaultAndCanBeTurnedOff() {
        assertTrue(ViewingPreferences.decode(emptyMap<String, Any>()).showPlaybackOverlay)
        assertFalse(ViewingPreferences.decode(mapOf("showPlaybackOverlay" to false)).showPlaybackOverlay)
        assertTrue(ViewingPreferences.decode(mapOf("showPlaybackOverlay" to "false")).showPlaybackOverlay)
    }

}
