package com.supervision.app.service.vpn

import com.supervision.app.data.repository.AppRestrictionRepository
import com.supervision.app.data.repository.BlockedRequestRepository
import com.supervision.app.data.repository.DomainClassificationRepository
import com.supervision.app.data.repository.UsageRepository
import com.supervision.app.domain.model.ClassificationCategory
import com.supervision.app.service.classification.DomainIntelligenceEngine
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DnsInterceptorSafeSearchTest {

    private lateinit var interceptor: DnsInterceptor

    @Before
    fun setup() {
        interceptor = DnsInterceptor(
            classificationRepo = mockk<DomainClassificationRepository>(relaxed = true),
            blockedRequestRepo = mockk<BlockedRequestRepository>(relaxed = true),
            intelligenceEngine = mockk<DomainIntelligenceEngine>(relaxed = true),
            appRestrictionRepo = mockk<AppRestrictionRepository>(relaxed = true),
            usageRepo = mockk<UsageRepository>(relaxed = true)
        )
    }

    @Test
    fun `brave search and its image cdn subdomains are completely blocked`() = runTest {
        val braveSearchDomains = listOf(
            "search.brave.com",
            "imgs.search.brave.com",
            "tiles.search.brave.com",
            "cdn.search.brave.com",
            "safe.search.brave.com"
        )
        for (domain in braveSearchDomains) {
            val decision = interceptor.shouldBlock(domain)
            assertTrue("Expected $domain to be blocked", decision.blocked)
            assertEquals(ClassificationCategory.OTHER_ADULT_MATERIAL, decision.category)
        }
        // Brave browser updates/main site remain unaffected
        assertFalse(interceptor.isBraveSearchDomain("brave.com"))
    }

    @Test
    fun `safe search targets map google bing duckduckgo and yandex`() {
        assertEquals("forcesafesearch.google.com", interceptor.getSafeSearchTarget("www.google.com"))
        assertEquals("forcesafesearch.google.com", interceptor.getSafeSearchTarget("images.google.com"))
        assertEquals("forcesafesearch.google.com", interceptor.getSafeSearchTarget("google.co.in"))
        assertEquals("strict.bing.com", interceptor.getSafeSearchTarget("www.bing.com"))
        assertEquals("safe.duckduckgo.com", interceptor.getSafeSearchTarget("duckduckgo.com"))
        assertEquals("familysearch.yandex.com", interceptor.getSafeSearchTarget("yandex.com"))
        assertNull(interceptor.getSafeSearchTarget("wikipedia.org"))
    }

    @Test
    fun `doh bypass domains are blocked silently without polluting block history`() = runTest {
        val dohDomains = listOf("dns.google", "cloudflare-dns.com", "one.one.one.one", "doh.brave.com")
        for (domain in dohDomains) {
            val decision = interceptor.shouldBlock(domain)
            assertTrue("Expected DoH domain $domain to be blocked", decision.blocked)
            assertFalse("DoH suppression should not record in user block history", decision.recordInHistory)
        }
    }
}
