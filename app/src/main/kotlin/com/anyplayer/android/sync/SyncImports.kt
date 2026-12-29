package com.anyplayer.android.sync

import com.anyplayer.android.data.transfer.ConfigFiles
import com.anyplayer.android.data.transfer.MergePolicy
import com.anyplayer.android.data.transfer.format
import javax.inject.Inject
import com.anyplayer.android.data.transfer.ImportSummary
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject

/** Shared with Settings' state-transfer status line; sync status remains about transport. */
@Singleton
class SyncImportStatus @Inject constructor() {
    private val mutableMessage = MutableStateFlow<String?>(null)
    val message = mutableMessage.asStateFlow()
    internal fun publish(message: String) { mutableMessage.value = message }
}

/** Imports data from the sync server and reports the outcome. */
class SyncImports @Inject constructor(
    private val config: ConfigFiles,
    private val status: SyncImportStatus,
) {
    suspend fun apply(file: JsonObject, policy: MergePolicy): Boolean = apply {
        config.importJson(file, policy, dryRun = false)
    }

    internal suspend fun apply(import: suspend () -> ImportSummary?): Boolean {
        try {
            import()?.let { status.publish(it.format("Sync import")) }
            return true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            status.publish("Sync import failed: ${e.message ?: "Unknown error"}")
            return false
        }
    }
}
