package org.matrix.vector.ui.store

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Everything the shared Store screen needs from its host to reach the catalogue and the device.
 * [StoreRepository] implements it for every app that hosts the Store, since how the repository is
 * read is a fact about the repository; what an app supplies is how the device is asked what is
 * installed and where a log line goes.
 */
interface StoreDataSource {
    /** The online module catalogue, updated by [refresh]. */
    val catalog: StateFlow<StoreCatalog>

    /** Whether a network refresh is in flight (drives pull-to-refresh). */
    val isRefreshing: StateFlow<Boolean>

    /** Installed module versions on this device, keyed by package name. */
    val installedVersions: StateFlow<Map<String, RepoVersion>>

    /** Reload the catalogue from the network; [force] bypasses any cache. */
    suspend fun refresh(force: Boolean = false)

    /** The full record for one module (README, all releases); null when unreachable. */
    suspend fun details(packageName: String): OnlineModule?

    /** [html] translated into [language], a BCP-47 tag; null when that could not be had. */
    suspend fun translate(html: String, language: String): String?

    /** The catalogue's titles and summaries in other languages. */
    val translations: StoreTranslations

    /** Re-read installed versions (e.g. after an install/uninstall). */
    fun refreshInstalled()
}

/**
 * The store's few persisted preferences, injected so the shared view model does not depend on any
 * app's settings store. Hosts that do not persist these can back them with in-memory defaults.
 */
interface StoreSettings {
    /** The release channel preference, as a raw token ("stable" / "beta"). */
    val updateChannel: StateFlow<String>

    /** Package names whose available update the user has muted. */
    val mutedUpdates: StateFlow<Set<String>>

    /** Store-tracked installs, keyed by package name. */
    val storeInstalls: StateFlow<Map<String, StoreInstall>>

    /** Whether everything the Store shows is translated, rather than what is asked for. */
    val translateStore: StateFlow<Boolean>
        get() = NOT_TRANSLATED

    fun setUpdateChannel(channel: String)

    /** Mute or un-mute the available update for [packageName] (the Details screen's options sheet). */
    fun setUpdatesMuted(packageName: String, muted: Boolean)
}

private val NOT_TRANSLATED = MutableStateFlow(false)
