package app.freshtuber.player

import app.freshtuber.ui.feed.LoadError
import app.freshtuber.ui.feed.toLoadError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import java.io.IOException

class BotCheckTest {

    @Test
    fun youtubeBotRefusalIsRecognised() {
        // As NewPipeExtractor reports a LOGIN_REQUIRED player answer behind a VPN.
        val refused = ContentNotAvailableException("Got error LOGIN_REQUIRED: \"Sign in to confirm you’re not a bot\"")
        assertTrue(BotCheck.matches(refused))
        assertTrue(BotCheck.matches(RuntimeException("wrapped", refused)))
        assertEquals(LoadError.BotCheck, refused.toLoadError())
    }

    @Test
    fun ordinaryFailuresAreNotABotCheck() {
        assertFalse(BotCheck.matches(IOException("timeout")))
        assertFalse(BotCheck.matches(ContentNotAvailableException("This video is private")))
        assertFalse(BotCheck.matches(NothingPlayableException()))
        assertEquals(LoadError.Network, IOException("timeout").toLoadError())
        assertEquals(LoadError.Unknown, NothingPlayableException().toLoadError())
    }
}
