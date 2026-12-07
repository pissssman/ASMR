package com.github.libretube.asmr

import android.content.Context
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import com.github.libretube.R
import kotlinx.coroutines.launch

/**
 * ASMR fork: the "YouTube account" section of the account settings screen.
 * Create it while the fragment is being constructed (it registers an activity result).
 */
class YouTubeAccountSection(private val fragment: Fragment) {
    private lateinit var status: Preference
    private lateinit var syncNow: Preference
    private lateinit var backupNow: Preference
    private lateinit var restore: Preference
    private lateinit var signOut: Preference

    private val signInLauncher = fragment.registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val context = fragment.context ?: return@registerForActivityResult
        runCatching { YouTubeSync.finishSignIn(context, result.data) }
            .onSuccess { syncAndReport() }
            .onFailure { toast(context.getString(R.string.youtube_sign_in_failed, it.message)) }
        updateUi()
    }

    fun addTo(screen: PreferenceScreen) {
        val context = screen.context
        val category = PreferenceCategory(context).apply {
            title = context.getString(R.string.youtube_account)
            isIconSpaceReserved = false
        }
        // add it first, so it's at the top of the screen
        category.order = -1
        screen.addPreference(category)

        status = Preference(context).apply {
            setIcon(R.drawable.ic_person)
            setOnPreferenceClickListener { if (!YouTubeSync.isSignedIn) signIn(); true }
        }
        syncNow = Preference(context).apply {
            title = context.getString(R.string.youtube_sync_now)
            setIcon(R.drawable.ic_update)
            setOnPreferenceClickListener { syncAndReport(); true }
        }
        backupNow = Preference(context).apply {
            title = context.getString(R.string.youtube_backup_now)
            summary = context.getString(R.string.youtube_backup_now_summary)
            setIcon(R.drawable.ic_backup)
            setOnPreferenceClickListener { backup(); true }
        }
        restore = Preference(context).apply {
            title = context.getString(R.string.youtube_restore_backup)
            setIcon(R.drawable.ic_restore)
            setOnPreferenceClickListener { restoreBackup(); true }
        }
        signOut = Preference(context).apply {
            title = context.getString(R.string.youtube_stop_syncing)
            summary = context.getString(R.string.youtube_stop_syncing_summary)
            setIcon(R.drawable.ic_close)
            setOnPreferenceClickListener {
                YouTubeSync.signOut()
                updateUi()
                true
            }
        }
        listOf(status, syncNow, backupNow, restore, signOut).forEach { category.addPreference(it) }
        updateUi()
    }

    private fun updateUi() {
        if (!::status.isInitialized) return
        val context = status.context
        val signedIn = YouTubeSync.isSignedIn
        status.title = context.getString(
            if (signedIn) R.string.youtube_signed_in else R.string.youtube_sign_in
        )
        status.summary = if (signedIn) {
            val last = YouTubeSync.lastSyncTime
            if (last == 0L) {
                context.getString(R.string.youtube_never_synced)
            } else {
                context.getString(
                    R.string.youtube_last_synced,
                    DateUtils.getRelativeTimeSpanString(last).toString()
                )
            }
        } else {
            context.getString(R.string.youtube_sign_in_summary)
        }
        syncNow.isVisible = signedIn
        backupNow.isVisible = signedIn
        restore.isVisible = signedIn
        restore.summary = YouTubeSync.backups(context).firstOrNull()?.let {
            context.getString(
                R.string.youtube_restore_backup_summary,
                DateUtils.getRelativeTimeSpanString(it.lastModified()).toString()
            )
        } ?: context.getString(R.string.youtube_no_backups)
        signOut.isVisible = signedIn
    }

    private fun signIn() {
        val activity = fragment.activity ?: return
        fragment.lifecycleScope.launch {
            runCatching { YouTubeSync.startSignIn(activity) }
                .onSuccess { result ->
                    val pendingIntent = result.pendingIntent
                    if (result.hasResolution() && pendingIntent != null) {
                        signInLauncher.launch(
                            IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                        )
                    } else {
                        YouTubeSync.markSignedIn()
                        updateUi()
                        syncAndReport()
                    }
                }
                .onFailure { toast(activity.getString(R.string.youtube_sign_in_failed, it.message)) }
        }
    }

    private fun syncAndReport() {
        val context = fragment.context?.applicationContext ?: return
        toast(context.getString(R.string.youtube_syncing))
        YouTubeSync.appScope.launch {
            val result = runCatching { YouTubeSync.sync(context) }
            result.onSuccess { sync ->
                if (sync == null) {
                    toast(context.getString(R.string.youtube_sign_in_again))
                } else {
                    toast(describe(context, sync))
                }
            }.onFailure {
                toast(context.getString(R.string.youtube_sync_failed, it.message))
            }
            updateUi()
        }
    }

    private fun describe(context: Context, sync: YouTubeSync.SyncResult): String {
        val lines = mutableListOf(
            context.getString(
                R.string.youtube_sync_result,
                sync.addedInApp, sync.removedInApp, sync.addedOnYouTube, sync.removedOnYouTube
            )
        )
        if (sync.skippedRemovals > 0) {
            lines += context.getString(
                R.string.youtube_sync_skipped,
                sync.skippedRemovals,
                YouTubeSync.MAX_REMOVALS_PER_SYNC
            )
        }
        if (sync.quotaReached) {
            lines += context.getString(R.string.youtube_sync_quota)
        }
        if (sync.errors.isNotEmpty()) {
            lines += context.getString(R.string.youtube_sync_errors, sync.errors.size)
        }
        return lines.joinToString("\n")
    }

    private fun backup() {
        val context = fragment.context?.applicationContext ?: return
        YouTubeSync.appScope.launch {
            val ok = runCatching { YouTubeSync.backupNow(context) }.getOrDefault(false)
            toast(context.getString(if (ok) R.string.youtube_backup_saved else R.string.youtube_backup_failed))
            updateUi()
        }
    }

    private fun restoreBackup() {
        val context = fragment.context?.applicationContext ?: return
        YouTubeSync.appScope.launch {
            val restored = runCatching { YouTubeSync.restoreLatestBackup(context) }.getOrNull()
            toast(
                if (restored == null) {
                    context.getString(R.string.youtube_restore_failed)
                } else {
                    context.getString(R.string.youtube_restored, restored)
                }
            )
            updateUi()
        }
    }

    private fun toast(message: String) {
        val context = fragment.context?.applicationContext ?: return
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }
}
