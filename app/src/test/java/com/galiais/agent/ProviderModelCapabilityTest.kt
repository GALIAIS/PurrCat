package com.galiais.agent

import org.junit.Assert.*
import org.junit.Test

class ProviderModelCapabilityTest {
    @Test fun searchKeyBelongsToOneVendorAndEndpoint() {
        fun key(api: String, url: String = "") = com.galiais.agent.engine.webSearchKeyId(api, url)
        assertNotEquals(key("tavily"), key("brave"))
        val a = key("tavily", "https://EXAMPLE.com:443/api/")
        assertEquals(a, key("tavily", "https://example.com/api"))
        for (url in listOf("", "https://example.com:9443/api", "http://example.com/api", "https://other.example/api", "https://example.com/other")) {
            assertNotEquals(a, key("tavily", url))
        }
        assertTrue(runCatching { key("tavily", "https://x@example.com/api") }.isFailure)
    }
}
