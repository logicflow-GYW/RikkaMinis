package com.rikkaminis.app.browser

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserFirstUseTest {
    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: error("user.dir unset"))
        while (dir != null) {
            val file = File(dir, relative)
            if (file.exists()) return file.readText()
            dir = dir.parentFile
        }
        error("$relative not found")
    }

    @Test fun `chat rendering and reclaim hooks never create a browser pool`() {
        val app = source("src/android/app/src/main/java/com/rikkaminis/app/MinisApp.kt")
        val reclaims = app.lines().filter { it.contains(".evictIdleTabs()") }
        assertEquals(3, reclaims.size)
        assertTrue(reclaims.all { it.contains("existingSharedBrowserPool?.evictIdleTabs()") })
        val access = source(
            "src/android/app/src/main/java/com/rikkaminis/app/sandbox/offload/SessionHistoryAccess.kt",
        )
        assertTrue(access.contains("existingSharedBrowserPool?.hasActiveWorkFor(id) == true"))
        assertFalse(access.contains("app.sharedBrowserTabPool.hasActiveWorkFor"))

        val screen = source(
            "src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatScreen.kt",
        )
        val provider = screen.substringAfter("CompositionLocalProvider(")
            .substringBefore("LocalMarkdownFontScale provides")
        assertTrue(provider.contains("LocalBrowserPoolLookup provides"))
        assertFalse(provider.contains("viewModel.browserTabPool"))
        val previews = source(
            "src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatMiscViews.kt",
        )
        assertTrue(previews.contains("val lookup = LocalBrowserPoolLookup.current"))
        assertEquals(2, previews.split("lookup()?.activeManager?.captureLiveSnapshot()").size - 1)
    }

    @Test fun `first tool bind is off main and serialized with chat disposal`() {
        val vm = source(
            "src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatViewModel.kt",
        )
        val getter = vm.substringAfter("val browserTabPool: BrowserTabPool")
            .substringBefore("internal val _showBrowserSheet")
        assertTrue(getter.contains("synchronized(browserPoolLock)"))
        assertTrue(getter.contains("if (browserPoolClosed) throw CancellationException"))
        assertTrue(getter.contains("pool.dispose()"))
        assertFalse(getter.contains("by lazy"))
        val tools = source(
            "src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatPromptAndTools.kt",
        )
        assertTrue(tools.contains("withContext(Dispatchers.IO) { browserTabPool }"))
    }

    @Test fun `pending first load survives save and eviction but navigation wins`() {
        val url = "https://example.org/history"
        val pending = tabUrlForRestore("", url)
        assertEquals(url, rememberEvictedUrl(pending))
        assertEquals(mapOf(7 to url), mergedTabUrls(listOf(7 to pending), emptyMap()))
        assertEquals("https://example.org/next", tabUrlForRestore("https://example.org/next", url))
        assertEquals("about:blank", tabUrlForRestore("about:blank", url))
        assertTrue(mergedTabUrls(listOf(7 to tabUrlForRestore("", null)), emptyMap()).isEmpty())
    }

    @Test fun `opening a fourth link retains the other three URLs without exceeding the live cap`() {
        val saved = linkedMapOf(2 to "a", 5 to "b", 8 to "c")
        val plan = BrowserTabPool.planTabRestore(saved.keys.toList(), emptyList(), 8, BrowserTabPool.MAX_TABS - 1)
        assertEquals(8, plan.selectedTabId)
        assertTrue(8 in plan.restoreIds)
        assertEquals(9, plan.nextTabId)
        val live = plan.restoreIds.map { it to tabUrlForRestore("", saved[it]) } + (plan.nextTabId to "new")
        assertEquals(BrowserTabPool.MAX_TABS, live.size)
        val remaining = saved - plan.restoreIds.toSet()
        assertEquals(saved + (9 to "new"), mergedTabUrls(live, remaining))
    }

    @Test fun `normal restore keeps order and selection and never duplicates existing tabs`() {
        val plan = BrowserTabPool.planTabRestore(listOf(4, 6, 9), listOf(6), 9)
        assertEquals(listOf(4, 9), plan.restoreIds)
        assertEquals(listOf(6), plan.droppedIds)
        assertEquals(9, plan.selectedTabId)
        assertEquals(10, plan.nextTabId)
        val stale = BrowserTabPool.planTabRestore(listOf(5, 6), emptyList(), 99)
        assertEquals(5, stale.selectedTabId)
    }
}
