package app.tvlink.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaHttpTest {
    @Test
    fun rangedHeadHasTheSameHeadersAsGetButSendsNoBody() {
        val lines = listOf("HEAD /movie?id=2 HTTP/1.1", "rAnGe: bytes=5-20", "").iterator()
        val request = assertNotNull(MediaHttp.parseRequest { lines.next() })
        assertTrue(request.isSupported)
        assertEquals("movie", request.path)
        val head = MediaHttp.response(request, "video/mp4", 8)
        val get = MediaHttp.response(request.copy(method = "GET"), "video/mp4", 8)
        assertEquals(get.headers, head.headers)
        assertTrue("Content-Range: bytes 5-7/8" in head.headers, head.headers)
        assertTrue("Content-Length: 3" in head.headers, head.headers)
        assertEquals(0L, head.bytesToSend)
        assertEquals(5L, get.from)
        assertEquals(3L, get.bytesToSend)
    }

    @Test
    fun rejectsMultipleRangesReversedAndOverflowingOffsets() {
        val ranges = listOf("0-1,2-3", "3-2", "9223372036854775808-", "7-", "-0", "-")
        for (range in ranges) {
            val request = MediaHttp.Request("GET", "clip", "bytes=$range")
            val response = MediaHttp.response(request, "audio/mpeg", 7)
            assertTrue(response.headers.startsWith("HTTP/1.1 416"), range)
            assertTrue("Content-Range: bytes */7" in response.headers, response.headers)
            assertEquals(0L, response.bytesToSend)
        }
    }

    @Test
    fun recognizesOnlyTheAllowedSourceAndSupportedFileExtensions() {
        assertTrue(MediaHttp.isAllowedSource("fe80:0:0:0:0:0:0:1%eth0", "fe80::1"))
        assertFalse(MediaHttp.isAllowedSource("fe80::2", "fe80::1"))
        assertEquals("video/mp4", MediaHttp.mimeOf("片名.MP4"))
        assertEquals("application/octet-stream", MediaHttp.mimeOf("clip"))
    }

    @Test
    fun shutdownWaitsForBothOpeningAndClosingReadersBeforeDeletion() {
        var deletes = 0
        val leases = MediaReadLeases<String> { deletes++ }
        assertTrue(leases.reserve())
        assertTrue(leases.admit("first"))
        assertTrue(leases.reserve())

        assertEquals(listOf("first"), leases.seal())
        assertFalse(leases.reserve())
        assertFalse(leases.admit("second"))
        assertNull(leases.takeDrainedCallback())
        leases.detach("first")
        assertNull(leases.finish())
        assertEquals(0, deletes)
        val drained = assertNotNull(leases.finish())
        drained()
        assertEquals(1, deletes)
        assertTrue(leases.seal().isEmpty())
        assertNull(leases.takeDrainedCallback())
    }
}
