package com.anyplayer.android.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncBaseStoreTest {
    /** Keeps the app's own preferences out of the test. */
    private val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(TEST_FILE, mode)
    }

    @After fun tearDown() { context.deleteSharedPreferences(TEST_FILE) }

    @Test fun restoredPairsAreMarkedPerAccountAndSurviveClearingTheBase() = runBlocking {
        val a = "http://server#a"
        val b = "http://server#b"
        val store = SharedPreferencesSyncBaseStore(context)
        store.markPairsRestored(b)
        assertTrue(store.pairsRestored(b))
        assertFalse(store.pairsRestored(a))
        assertTrue(context.getSharedPreferences("", Context.MODE_PRIVATE).getBoolean("pairs_restored_$b", false))
        assertTrue("A mark is not a legacy base", store.legacyTargets().isEmpty())
        store.set(SyncBase.PLAYLISTS, b, "signature")
        store.clear(b)
        assertNull(store.get(SyncBase.PLAYLISTS, b))
        assertTrue(SharedPreferencesSyncBaseStore(context).pairsRestored(b))
    }

    @Test fun answersAndUploadsInDoubtSurviveARestartOfTheirAccountOnly() = runBlocking {
        val a = "http://server#a"
        val b = "http://server#b"
        val answer = PlaylistAnswer("here", "there", PlaylistChoice.DISMISSED)
        SharedPreferencesSyncBaseStore(context).run {
            setAnswer(a, answer); setSentPlaylists(a, "sent"); set(SyncBase.PLAYLISTS, a, "remote", "local", pairs = true)
        }
        val store = SharedPreferencesSyncBaseStore(context)
        assertEquals(answer, store.answer(a)); assertEquals("sent", store.sentPlaylists(a))
        assertEquals(SyncSignatures("remote", "local", pairs = true), store.get(SyncBase.PLAYLISTS, a))
        assertNull(store.answer(b)); assertNull(store.sentPlaylists(b))
        store.setAnswer(a, null); store.setSentPlaylists(a, null)
        assertNull(store.answer(a)); assertNull(store.sentPlaylists(a))
        store.setAnswer(a, answer); store.setSentPlaylists(a, "sent")
        store.clear(a)
        assertNull(store.answer(a)); assertNull(store.sentPlaylists(a)); assertNull(store.get(SyncBase.PLAYLISTS, a))
    }

    @Test fun anUnsettledQuestionIsNeverLost() = runBlocking {
        val a = "http://server#a"
        for ((stored, choice) in listOf("OPEN here there" to "OPEN", "LOCAL here there" to "LOCAL", "SERVER here there" to "SERVER", "SERVER here there 7" to "SERVER",
            "DISMISSED here there" to "DISMISSED", "LATER here there" to "OPEN", "LOCAL here" to "OPEN", "" to "OPEN", "1 2 3 4 5 6" to "OPEN")) {
            context.getSharedPreferences("", Context.MODE_PRIVATE).edit().putString("answer_$a", stored).commit()
            val store = SharedPreferencesSyncBaseStore(context)
            assertEquals(stored, choice, store.answer(a)?.choice?.name)
            assertNull(store.answer("http://server#b"))
            store.setAnswer(a, null)
            assertNull(stored, SharedPreferencesSyncBaseStore(context).answer(a))
        }
    }

    @Test fun anAgreementAndItsVersionAreStoredTogether() = runBlocking {
        val a = "http://server#a"
        SharedPreferencesSyncBaseStore(context).run {
            set(SyncBase.PLAYLISTS, a, "one", version = 7)
            set(SyncBase.PLAYLISTS, a, "two", version = 5)
            set(SyncBase.PLAYLISTS, a, "three")
        }
        val store = SharedPreferencesSyncBaseStore(context)
        assertEquals("never lowered by an agreement", 7L, store.version(a))
        assertEquals("three", store.get(SyncBase.PLAYLISTS, a)?.remote)
        assertNull(store.version("http://server#b"))
        store.recordVersion(a, 2)
        assertEquals("never lowered by an enclosing snapshot", 7L, store.version(a))
        store.recordRollback(a, 2)
        assertEquals("a restored server counts from its own version", 2L, store.version(a))
        assertEquals(LOST_AGREEMENT, store.get(SyncBase.PLAYLISTS, a)?.remote)
    }

    @Test fun aRestoreInProgressIsKnownAfterARestartUntilItIsDone() = runBlocking {
        val a = "http://server#a"
        val restore = PairRestore("before", "old", "after")
        SharedPreferencesSyncBaseStore(context).setRestoring(a, restore)
        val store = SharedPreferencesSyncBaseStore(context)
        assertEquals(restore, store.restoring(a))
        assertNull(store.restoring("http://server#b"))
        assertFalse(store.pairsRestored(a))
        store.markPairsRestored(a)
        assertNull(store.restoring(a))
        assertTrue(store.pairsRestored(a))
    }

    private companion object { const val TEST_FILE = "sync_base_store_test" }
}
