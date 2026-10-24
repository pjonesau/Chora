package com.craftworks.music.managers

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class FavoriteChange(val id: String, val isFavorite: Boolean)
data class RatingChange(val id: String, val rating: Int)

object DataRefreshManager {
    private val _dataSourceChangedEvent = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)
    val dataSourceChangedEvent = _dataSourceChangedEvent.asSharedFlow()

    @Volatile
    private var loadFailedOffline = false

    private val _favoriteChanges = MutableSharedFlow<FavoriteChange>(extraBufferCapacity = 64)
    val favoriteChanges = _favoriteChanges.asSharedFlow()

    private val _ratingChanges = MutableSharedFlow<RatingChange>(extraBufferCapacity = 64)
    val ratingChanges = _ratingChanges.asSharedFlow()

    fun notifyDataSourcesChanged() {
        _dataSourceChangedEvent.tryEmit(Unit)
    }

    /** A request could not reach the server; the next network to come up reloads the screens. */
    fun notifyLoadFailedOffline() {
        loadFailedOffline = true
    }

    /**
     * The screens load once and then only on [dataSourceChangedEvent], so a start made before the
     * network was up - a TV that woke before its Wi-Fi did - would stay empty until the app was
     * killed. When a network becomes available after such a failure, send that event so every
     * screen tries again.
     */
    fun watchNetwork(context: Context) {
        val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
        connectivityManager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (loadFailedOffline) {
                    loadFailedOffline = false
                    notifyDataSourcesChanged()
                }
            }
        })
    }

    suspend fun notifyFavoriteChanged(id: String, isFavorite: Boolean) =
        _favoriteChanges.emit(FavoriteChange(id, isFavorite))

    suspend fun notifyRatingChanged(id: String, rating: Int) =
        _ratingChanges.emit(RatingChange(id, rating))
}
