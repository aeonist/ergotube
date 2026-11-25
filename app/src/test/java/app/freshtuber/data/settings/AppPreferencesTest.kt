package app.freshtuber.data.settings

import org.junit.Assert.*
import org.junit.Test

class AppPreferencesTest {
    @Test fun `defaults download on any network and avoid mixed-in shorts`() {
        val settings = AppPreferences()
        // Since build 43 a download starts on mobile data too; Wi-Fi only is opt-in.
        assertFalse(settings.enabled(AppFeature.DownloadsWifi))
        assertFalse(settings.enabled(AppFeature.ShortsInFeeds))
        // Since build 32 lists read top to bottom unless switched off; YouTube's tap controls are opt-in.
        assertTrue(settings.enabled(AppFeature.TraditionalScroll))
        assertEquals("scroll_top_down", AppFeature.TraditionalScroll.key)
        assertFalse(settings.enabled(AppFeature.YouTubeTapControls))
        assertTrue(settings.enabled(AppFeature.ShortsTab))
        assertEquals(720, settings.downloadQuality)
        assertEquals(ThemeMode.System, settings.theme)
    }
    @Test fun `network preferences are independent and support auto`() {
        val settings = AppPreferences(wifiQuality = 0, mobileQuality = 480)
        assertEquals(0, settings.playbackQuality(wifi = true))
        assertEquals(480, settings.playbackQuality(wifi = false))
        assertTrue(settings.enabled(AppFeature.MiniPlayerTapOpens))
    }
    @Test fun `feature settings have independent persisted keys`() {
        assertEquals(AppFeature.entries.size, AppFeature.entries.map { it.key }.toSet().size)
        val changed = AppPreferences().copy(features = AppPreferences().features + (AppFeature.SponsorBlock to false))
        assertFalse(changed.enabled(AppFeature.SponsorBlock))
        assertTrue(changed.enabled(AppFeature.BackgroundPlayback))
    }
}
