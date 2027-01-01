package me.rerere.rikkahub.data.datastore

import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("DEPRECATION")
class SearchServiceRemovalTest {
    @Test
    fun `legacy RikkaHub search service is removed on normalization`() {
        val bing = SearchServiceOptions.BingLocalOptions()
        val tavily = SearchServiceOptions.TavilyOptions()
        val rikkaHub = SearchServiceOptions.RikkaHubOptions()
        val settings = Settings().copy(
            searchServices = listOf(bing, rikkaHub, tavily),
            searchServiceSelected = 2,
        )

        val normalized = settings.normalized()

        assertEquals(listOf<SearchServiceOptions>(bing, tavily), normalized.searchServices)
        assertEquals(1, normalized.searchServiceSelected)
        assertEquals(tavily, normalized.searchServices[normalized.searchServiceSelected])
    }

    @Test
    fun `selected removed search service falls back to the remaining item at the same index`() {
        val bing = SearchServiceOptions.BingLocalOptions()
        val rikkaHub = SearchServiceOptions.RikkaHubOptions()
        val tavily = SearchServiceOptions.TavilyOptions()
        val settings = Settings().copy(
            searchServices = listOf(bing, rikkaHub, tavily),
            searchServiceSelected = 1,
        )

        val normalized = settings.normalized()

        assertEquals(listOf<SearchServiceOptions>(bing, tavily), normalized.searchServices)
        assertEquals(1, normalized.searchServiceSelected)
        assertEquals(tavily, normalized.searchServices[normalized.searchServiceSelected])
    }

    @Test
    fun `removing the only search service restores the default`() {
        val settings = Settings().copy(
            searchServices = listOf(SearchServiceOptions.RikkaHubOptions()),
            searchServiceSelected = 0,
        )

        val normalized = settings.normalized()

        assertEquals(1, normalized.searchServices.size)
        assertTrue(normalized.searchServices.single() is SearchServiceOptions.BingLocalOptions)
        assertEquals(0, normalized.searchServiceSelected)
    }
}
