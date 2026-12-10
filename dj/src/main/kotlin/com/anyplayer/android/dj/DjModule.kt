package com.anyplayer.android.dj

import android.content.Context
import com.anyplayer.android.data.settings.DjSettingsStore
import com.anyplayer.android.data.settings.SyncSettingsStore
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

@Module
@InstallIn(SingletonComponent::class)
abstract class DjModule {
    @Binds abstract fun controller(implementation: DefaultDjController): DjController
    companion object {
        @Provides @Singleton fun voiceCatalog(http: OkHttpClient, sync: SyncSettingsStore, diagnostics: DjDiagnostics) =
            VoiceCatalog(http, sync, diagnostics)
        @Provides @Singleton fun passageRepository(@ApplicationContext context: Context, http: OkHttpClient,
            sync: SyncSettingsStore, diagnostics: DjDiagnostics): PassageRepository = PassageRepository(
            http, sync, PreferencePassageStateStore(context), CoroutineScope(SupervisorJob() + Dispatchers.IO), diagnostics,
        )
        @Provides @Singleton fun remote(http: OkHttpClient, sync: SyncSettingsStore, settings: DjSettingsStore,
            diagnostics: DjDiagnostics) = RemoteBreakGenerator(http, sync, settings, diagnostics)
    }
}
