package com.anyplayer.android.sync

import com.anyplayer.android.data.transfer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class SyncImportsTest {
    private class Fixture {
        val config = FakeConfig()
        val status = SyncImportStatus()
        val imports = SyncImports(config, status)
    }
    @Test fun `import summary reaches status`() = runTest {
        val f = Fixture()
        f.config.summary = ImportSummary(playlistsAdded = 2, warnings = listOf("legacy warning"))
        assertTrue(f.imports.apply(JsonObject(emptyMap()), MergePolicy.MERGE_KEEP_LOCAL))
        assertEquals(f.config.summary.format("Sync import"), f.status.message.value)
    }
    @Test fun `import failure is described as import failure not server availability`() = runTest {
        val f = Fixture()
        f.config.onImport = { error("invalid config") }
        assertFalse(f.imports.apply(JsonObject(emptyMap()), MergePolicy.REPLACE_ALL))
        assertEquals("Sync import failed: invalid config", f.status.message.value)
    }
    @Test fun `import cancellation propagates without publishing misleading failure`() = runTest {
        val f = Fixture()
        f.config.onImport = { throw CancellationException("cancelled") }
        try { f.imports.apply(JsonObject(emptyMap()), MergePolicy.REPLACE_ALL); fail("Cancellation swallowed") }
        catch (_: CancellationException) { assertNull(f.status.message.value) }
    }
}
