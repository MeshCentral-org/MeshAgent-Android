package com.meshcentral.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Chat links must be told apart from other pages.
class ChatLinkTest {
    @Test
    fun recognizesMessengerLinks() {
        assertTrue(isChatLink("https://example.com:443/messenger?id=meshmessenger/node%2F%2Fabc/user%2F%2Fadmin"))
        assertTrue(isChatLink("https://example.com:443/customer/messenger?id=meshmessenger/node%2F%2Fabc/user%2F%2Fadmin"))
    }

    @Test
    fun treatsOtherLinksAsPages() {
        assertFalse(isChatLink("https://example.com/"))
        assertFalse(isChatLink("https://example.com/messenger"))
        assertFalse(isChatLink("https://example.com/page?next=/messenger?id=meshmessenger/a"))
    }
}
