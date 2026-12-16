package com.example

import android.content.Context
import com.example.data.local.AppDatabase
import com.example.data.local.SessionStorage
import com.example.data.remote.InstagramApiClient
import com.example.data.remote.WebViewApiBridge
import com.example.data.repository.InstagramRepository
import com.example.service.WorldAutoFollowManager

class AppContainer private constructor(appContext: Context) {

    val webBridge = WebViewApiBridge(appContext)
    val api = InstagramApiClient(webBridge)
    val sessionStorage = SessionStorage(appContext)
    val dao = AppDatabase.getInstance(appContext).appDao()
    val repository = InstagramRepository(api, sessionStorage, dao)
    val worldAutoFollowManager = WorldAutoFollowManager(repository)

    companion object {
        @Volatile
        private var INSTANCE: AppContainer? = null

        fun get(context: Context): AppContainer {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: AppContainer(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
