package io.github.agegr.piweb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadTest {
    @Test fun namesTheFileAsTheComputerDoes() {
        assertEquals("bash-output.log", givenName("attachment; filename=\"bash-output.log\""))
        assertEquals("notes.md", givenName("attachment; filename=notes.md; size=3"))
        // Both: the plain one has lost what is not ASCII.
        assertEquals("笔记 1+1.md", givenName("attachment; filename=\"__ 1+1.md\"; filename*=UTF-8''%E7%AC%94%E8%AE%B0%201+1.md"))
        assertNull(givenName("attachment"))
        assertNull(givenName(null))
    }
}
