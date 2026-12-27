package com.yatharth.musitify.data

import com.yatharth.musitify.data.viewmodel.AuthViewModel
import com.yatharth.musitify.data.viewmodel.AccountViewModel
import com.yatharth.musitify.auth.AuthState
import com.yatharth.musitify.auth.SessionManager
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.data.repository.LibraryDownloadAdapter
import com.yatharth.musitify.data.repository.MediaControllerRepository
import com.yatharth.musitify.data.repository.NoOpSyncGateway
import com.yatharth.musitify.data.repository.PlaylistRepository
import com.yatharth.musitify.data.repository.SettingsRepository
import com.yatharth.musitify.data.repository.SongRepository
import com.yatharth.musitify.data.repository.StatsRepository
import com.yatharth.musitify.data.repository.SyncGateway
import com.yatharth.musitify.data.repository.SyncLibraryReconciler
import com.yatharth.musitify.data.repository.YouTubeSearchRepository
import com.yatharth.musitify.data.viewmodel.AddSongsViewModel
import com.yatharth.musitify.data.viewmodel.HomeScreenViewModel
import com.yatharth.musitify.data.viewmodel.PlaybackControllerViewModel
import com.yatharth.musitify.data.viewmodel.SettingsViewModel
import com.yatharth.musitify.data.viewmodel.StatsViewModel
import com.yatharth.musitify.engine.AudioPlayer
import com.yatharth.musitify.engine.DownloadLibrary
import com.yatharth.musitify.engine.EnginePaths
import com.yatharth.musitify.engine.PreviewPlayer
import com.yatharth.musitify.engine.engineModule
import com.yatharth.musitify.data.dao.SyncActionDao
import com.yatharth.musitify.network.SyncManager
import com.yatharth.musitify.network.syncModule
import com.yatharth.musitify.platform.AppPaths
import com.yatharth.musitify.service.IdManager
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module
import java.io.File

/** Koin replacement for the Hilt-injected repositories and ViewModels. */
val repositoryModule = module {
    single { SettingsRepository(get()) }
    single { ActionRepository(get(), get()) }
    single { SongRepository(get(), get(), get(), get()) }
    single { PlaylistRepository(get(), get(), get(), get(), get(), get()) }
    single { StatsRepository(get(), get(), get(), get()) }
    single {
        // The JavaFX player is created lazily on MediaControllerRepository.connect().
        MediaControllerRepository(get(), get(), get(), get(), playerProvider = { get<AudioPlayer>() })
    }
    single { IdManager(get()) }
    single { SyncLibraryReconciler(get(), get(), get(), get(), get()) }
    // App-wide sync runner (own scope). Uses whichever SyncGateway wins (syncModule overrides the no-op).
    single {
        // Signed-in state lives in syncModule; without it (some tests) sync isn't gated.
        SyncManager(
            get(), get(), get(),
            isSignedIn = {
                getKoin().getOrNull<SessionManager>()?.state?.value?.let { it is AuthState.SignedIn } ?: true
            },
            pendingChanges = get<SyncActionDao>().getUnsyncedCount(),
        )
    }
    single { YouTubeSearchRepository() }
    single {
        // A preview pauses the library, the way audio focus does on Android.
        val media = get<MediaControllerRepository>()
        PreviewPlayer(onStart = { media.controller.value?.pause() })
    }
    single<DownloadLibrary> { LibraryDownloadAdapter(get(), get(), get()) }
    // Replaced by the network port (ActionController) — a later module definition overrides this.
    single<SyncGateway> { NoOpSyncGateway }

    viewModelOf(::AddSongsViewModel)
    viewModelOf(::HomeScreenViewModel)
    viewModelOf(::PlaybackControllerViewModel)
    viewModelOf(::StatsViewModel)
    viewModelOf(::SettingsViewModel)
    viewModelOf(::AuthViewModel)
    viewModelOf(::AccountViewModel)
}

/** Engine paths for the app: songs in [AppPaths.musicDir], covers in [AppPaths.coversDir]. */
fun appEnginePaths(): EnginePaths = EnginePaths(
    songsDirProvider = { AppPaths.musicDir },
    engineDataDir = File(AppPaths.dataDir, "engine"),
    playlistCoversDir = AppPaths.coversDir,
)

/** Every Koin module the app needs: `startKoin { modules(appModules()) }`. */
fun appModules(): List<Module> = listOf(dataModule, engineModule(appEnginePaths()), repositoryModule, syncModule)
