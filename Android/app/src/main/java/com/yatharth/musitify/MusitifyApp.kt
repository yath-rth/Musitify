package com.yatharth.musitify

import android.app.Application
import com.yatharth.musitify.data.repository.MediaControllerRepository
import com.yatharth.musitify.network.LibrarySync
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class MusitifyApp : Application() {
    @Inject lateinit var mediaControllerRepository: MediaControllerRepository

    // Created at startup so it is listening when the user signs in or out.
    @Inject lateinit var librarySync: LibrarySync
    override fun onCreate() {
        super.onCreate()

        mediaControllerRepository.connect()
        librarySync.start()
    }
}