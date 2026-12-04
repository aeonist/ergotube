package app.freshtuber.data.downloads

import org.junit.Assert.*
import org.junit.Test

class DownloadRetryTest {
    @Test fun `network errors are retried a bounded number of times`() {
        assertTrue(DownloadRetry.shouldRetry("network", 0))
        assertTrue(DownloadRetry.shouldRetry("network", DownloadRetry.MAX_ATTEMPTS - 2))
        assertFalse(DownloadRetry.shouldRetry("network", DownloadRetry.MAX_ATTEMPTS - 1))
    }

    @Test fun `other failures are shown at once`() {
        listOf("unsupported", "space", "storage").forEach { assertFalse(DownloadRetry.shouldRetry(it, 0)) }
    }
}
