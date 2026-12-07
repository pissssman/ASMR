package com.github.libretube.asmr

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.github.libretube.api.SubscriptionHelper
import com.github.libretube.helpers.PreferenceHelper
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * ASMR fork: two-way sync between the app's subscriptions and the signed-in YouTube account.
 *
 * It compares both sides with the list from the last sync, so it can tell what was added or
 * removed on which side:
 * - subscribed on YouTube since the last sync -> subscribe in the app
 * - unsubscribed on YouTube -> unsubscribe in the app
 * - subscribed in the app -> subscribe on YouTube
 * - unsubscribed in the app -> unsubscribe on YouTube
 *
 * Safety:
 * - before every sync that changes YouTube, the account's list is saved to a backup file,
 *   which [restoreLatestBackup] can put back
 * - the first sync only adds, it never removes
 * - if one sync would remove more than [MAX_REMOVALS_PER_SYNC] channels on either side,
 *   it removes nothing and reports it instead, in case something went wrong
 */
object YouTubeSync {
    private const val YOUTUBE_SCOPE = "https://www.googleapis.com/auth/youtube"
    private const val PREF_SIGNED_IN = "asmr_youtube_signed_in"
    private const val PREF_LAST_SYNCED = "asmr_youtube_last_synced_ids"
    private const val PREF_LAST_SYNC_TIME = "asmr_youtube_last_sync_time"
    private const val BACKUP_DIR = "youtube_backups"
    private const val MAX_BACKUPS = 20
    const val MAX_REMOVALS_PER_SYNC = 10
    private const val AUTO_SYNC_INTERVAL_MILLIS = 60 * 60 * 1000L

    private val mutex = Mutex()

    /**
     * Runs syncs, backups and restores. Not tied to a screen, so leaving the settings page
     * doesn't cancel a long first sync halfway.
     */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    data class SyncResult(
        val addedInApp: Int = 0,
        val removedInApp: Int = 0,
        val addedOnYouTube: Int = 0,
        val removedOnYouTube: Int = 0,
        /** removals that were skipped by the safety limit */
        val skippedRemovals: Int = 0,
        /** YouTube's daily limit was hit; the rest is done on the next sync */
        val quotaReached: Boolean = false,
        val errors: List<String> = emptyList()
    )

    val isSignedIn: Boolean
        get() = PreferenceHelper.getBoolean(PREF_SIGNED_IN, false)

    val lastSyncTime: Long
        get() = PreferenceHelper.getString(PREF_LAST_SYNC_TIME, "0").toLongOrNull() ?: 0L

    private fun authorizationRequest() = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(YOUTUBE_SCOPE)))
        .build()

    /**
     * Start signing in. Returns the result straight away if access was granted before;
     * otherwise the caller must launch [AuthorizationResult.getPendingIntent] and pass the
     * returned data to [finishSignIn].
     */
    suspend fun startSignIn(activity: Activity): AuthorizationResult =
        Identity.getAuthorizationClient(activity).authorize(authorizationRequest()).await()

    fun finishSignIn(context: Context, data: Intent?): AuthorizationResult {
        val result = Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)
        markSignedIn()
        return result
    }

    fun markSignedIn() {
        PreferenceHelper.putBoolean(PREF_SIGNED_IN, true)
    }

    /**
     * Stop syncing. To fully remove the app's access to the account, the user removes it at
     * myaccount.google.com/connections.
     */
    fun signOut() {
        PreferenceHelper.putBoolean(PREF_SIGNED_IN, false)
        PreferenceHelper.remove(PREF_LAST_SYNCED)
        PreferenceHelper.remove(PREF_LAST_SYNC_TIME)
    }

    /**
     * Sync in the background when the app starts, at most once an hour.
     * Silent: if the sign-in needs renewing, nothing happens until the user opens settings.
     */
    fun syncInBackgroundIfDue(context: Context) {
        if (!isSignedIn) return
        if (System.currentTimeMillis() - lastSyncTime < AUTO_SYNC_INTERVAL_MILLIS) return
        val appContext = context.applicationContext
        appScope.launch {
            runCatching { sync(appContext) }
        }
    }

    /** Get an access token without showing anything, or null if the user must sign in again. */
    private suspend fun accessToken(context: Context): String? {
        val result = Identity.getAuthorizationClient(context)
            .authorize(authorizationRequest()).await()
        if (result.hasResolution()) return null
        return result.accessToken
    }

    /**
     * Sync now. Safe to call from anywhere; runs one sync at a time.
     * Returns null when not signed in or the sign-in has to be renewed in settings.
     */
    suspend fun sync(context: Context): SyncResult? = mutex.withLock {
        if (!isSignedIn) return null
        val token = accessToken(context) ?: return null
        try {
            withContext(Dispatchers.IO) { runSync(context, YouTubeAccountApi(token)) }
        } catch (e: YouTubeAccountApi.ApiException) {
            // daily limit already used up before anything could be read: try again tomorrow
            if (e.isQuotaExceeded()) SyncResult(quotaReached = true) else throw e
        }
    }

    private suspend fun runSync(context: Context, api: YouTubeAccountApi): SyncResult {
        val errors = mutableListOf<String>()
        val remote = api.listSubscriptions()
        val remoteIds = remote.map { it.channelId }.toSet()
        val localIds = SubscriptionHelper.getSubscriptionChannelIds().toSet()
        val lastSynced = PreferenceHelper.getStringSet(PREF_LAST_SYNCED, emptySet())
        val isFirstSync = lastSynced.isEmpty()

        val addToApp = (remoteIds - lastSynced) - localIds
        val addToYouTube = (localIds - lastSynced) - remoteIds
        var removeFromApp: Set<String> = if (isFirstSync) emptySet() else (lastSynced - remoteIds) intersect localIds
        var removeFromYouTube: Set<String> = if (isFirstSync) emptySet() else (lastSynced - localIds) intersect remoteIds

        var skipped = 0
        if (removeFromApp.size > MAX_REMOVALS_PER_SYNC || removeFromYouTube.size > MAX_REMOVALS_PER_SYNC) {
            skipped = removeFromApp.size + removeFromYouTube.size
            removeFromApp = emptySet()
            removeFromYouTube = emptySet()
        }

        if (addToYouTube.isNotEmpty() || removeFromYouTube.isNotEmpty()) {
            saveBackup(context, remote)
        }

        // app side
        if (addToApp.isNotEmpty()) {
            runCatching { SubscriptionHelper.importSubscriptions(addToApp.toList()) }
                .onFailure { errors += "Couldn't add ${addToApp.size} channels to the app: ${it.message}" }
        }
        removeFromApp.forEach { channelId ->
            runCatching { SubscriptionHelper.unsubscribe(channelId) }
                .onFailure { errors += "Couldn't remove $channelId from the app: ${it.message}" }
        }

        // YouTube side
        // YouTube allows about 200 new subscriptions a day per app. Once that daily limit is
        // hit, every further change fails too, so stop and leave the rest for the next sync.
        var quotaReached = false
        val addedIds = mutableSetOf<String>()
        for (channelId in addToYouTube) {
            runCatching { api.subscribe(channelId) }
                .onSuccess { addedIds += channelId }
                .onFailure {
                    if (it.isQuotaExceeded()) quotaReached = true
                    else errors += "Couldn't subscribe on YouTube to $channelId: ${it.message}"
                }
            if (quotaReached) break
        }
        val removedIds = mutableSetOf<String>()
        val subscriptionIds = remote.associate { it.channelId to it.subscriptionId }
        for (channelId in removeFromYouTube) {
            if (quotaReached) break
            val subscriptionId = subscriptionIds[channelId] ?: continue
            runCatching { api.unsubscribe(subscriptionId) }
                .onSuccess { removedIds += channelId }
                .onFailure {
                    if (it.isQuotaExceeded()) quotaReached = true
                    else errors += "Couldn't unsubscribe on YouTube from $channelId: ${it.message}"
                }
        }
        val addedOnYouTube = addedIds.size
        val removedOnYouTube = removedIds.size

        // remember what both sides look like now; anything that failed stays out, so the
        // next sync tries it again. If YouTube can't be asked again (daily limit), work it out.
        val nowOnYouTube = (if (quotaReached) null else runCatching { api.listSubscriptions() }.getOrNull())
            ?.map { it.channelId }?.toSet()
            ?: (remoteIds + addedIds - removedIds)
        val nowInApp = SubscriptionHelper.getSubscriptionChannelIds().toSet()
        // after skipped removals, those channels are only on one side, so the next sync adds
        // them back to the other side: a sudden mass removal is undone rather than spread
        PreferenceHelper.putStringSet(PREF_LAST_SYNCED, nowOnYouTube intersect nowInApp)
        PreferenceHelper.putString(PREF_LAST_SYNC_TIME, System.currentTimeMillis().toString())

        return SyncResult(
            addedInApp = addToApp.size,
            removedInApp = removeFromApp.size,
            addedOnYouTube = addedOnYouTube,
            removedOnYouTube = removedOnYouTube,
            skippedRemovals = skipped,
            quotaReached = quotaReached,
            errors = errors
        )
    }

    private fun Throwable.isQuotaExceeded() =
        this is YouTubeAccountApi.ApiException && code == 403 && message.orEmpty().contains("quotaExceeded")

    // ---- backups ----

    private fun backupDir(context: Context) = File(context.filesDir, BACKUP_DIR).apply { mkdirs() }

    fun backups(context: Context): List<File> =
        backupDir(context).listFiles { file -> file.extension == "json" }
            ?.sortedByDescending { it.name }
            .orEmpty()

    private fun saveBackup(context: Context, subscriptions: List<YouTubeAccountApi.RemoteSubscription>) {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val file = File(backupDir(context), "youtube-subscriptions_$stamp.json")
        file.writeText(
            YouTubeAccountApi.json.encodeToString(
                ListSerializer(YouTubeAccountApi.RemoteSubscription.serializer()),
                subscriptions
            )
        )
        backups(context).drop(MAX_BACKUPS).forEach { it.delete() }
    }

    /** Back up the account's list right now (also done automatically before syncs). */
    suspend fun backupNow(context: Context): Boolean = mutex.withLock {
        val token = accessToken(context) ?: return false
        withContext(Dispatchers.IO) { saveBackup(context, YouTubeAccountApi(token).listSubscriptions()) }
        true
    }

    /**
     * Re-subscribe on YouTube and in the app to every channel in the newest backup.
     * Doesn't remove anything. Returns how many channels were added back, or null if
     * there is no backup or the sign-in has to be renewed.
     */
    suspend fun restoreLatestBackup(context: Context): Int? = mutex.withLock {
        val backup = backups(context).firstOrNull() ?: return null
        val token = accessToken(context) ?: return null
        withContext(Dispatchers.IO) {
            val saved = YouTubeAccountApi.json.decodeFromString(
                ListSerializer(YouTubeAccountApi.RemoteSubscription.serializer()),
                backup.readText()
            )
            val api = YouTubeAccountApi(token)
            val onYouTube = api.listSubscriptions().map { it.channelId }.toSet()
            val inApp = SubscriptionHelper.getSubscriptionChannelIds().toSet()
            var restored = 0
            saved.filter { it.channelId !in onYouTube }.forEach {
                if (runCatching { api.subscribe(it.channelId) }.isSuccess) restored++
            }
            val missingInApp = saved.map { it.channelId }.filter { it !in inApp }
            if (missingInApp.isNotEmpty()) {
                runCatching { SubscriptionHelper.importSubscriptions(missingInApp) }
            }
            // restored channels count as synced, so the next sync doesn't undo the restore
            PreferenceHelper.putStringSet(
                PREF_LAST_SYNCED,
                PreferenceHelper.getStringSet(PREF_LAST_SYNCED, emptySet()) + saved.map { it.channelId }
            )
            restored
        }
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
        addOnCanceledListener { cont.cancel() }
    }
}
