package com.github.libretube.asmr

import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.helpers.PreferenceHelper

/**
 * ASMR fork: keeps the settings menu short.
 *
 * Settings listed in [hiddenKeys] stay fully working in the code, they are only removed
 * from the settings screens. Settings in [lockedValues] are also forced to a fixed value
 * on every app start. Keeping this in one file (instead of editing upstream's settings
 * XML) keeps merges from LibreTube easy.
 */
object AsmrSettings {
    private val lockedValues: Map<String, Any> = mapOf(
        // new-upload notifications: removed
        PreferenceKeys.NOTIFICATION_ENABLED to false,
        // DeArrow: off
        PreferenceKeys.DEARROW to false,
        PreferenceKeys.CONTRIBUTE_TO_DEARROW to false,
        // keep playing with the screen off
        PreferenceKeys.PAUSE_ON_SCREEN_OFF to false,
        // history on, always resume where you left off
        PreferenceKeys.WATCH_HISTORY_TOGGLE to true,
        PreferenceKeys.SEARCH_HISTORY_TOGGLE to true,
        "watch_positions" to "always",
        // updates come from this fork, not LibreTube
        PreferenceKeys.AUTOMATIC_UPDATE_CHECKS to false,
        PreferenceKeys.DATA_SAVER_MODE to "disabled",
    )

    private val hiddenKeys = setOf(
        // main settings screen
        "notifications",
        "update",
        // history
        "search_history_toggle",
        "watch_history_toggle",
        "watch_positions",
        // general
        "language",
        "orientation",
        "external_download_provider",
        "local_return_youtube_dislikes",
        "automatic_update_checks",
        "data_saver_mode_key",
        "new_videos_badge",
        // appearance
        "icon_change",
        "grid",
        "grid_landscape",
        // player gestures
        "player_swipe_controls",
        "fullscreen_gestures",
        "player_pinch_control",
        "double_tap_seek",
        "long_press_fast_forward",
        // fullscreen and autoplay
        "auto_fullscreen",
        "fullscreen_orientation",
        "autoplay_countdown",
        // captions
        "system_caption_style",
        "caption_settings",
        "rich_caption_rendering",
        "captions_size",
        "default_subtitle",
        // player misc
        "buffering_goal",
        "alternative_pip_controls",
        "auto_fullscreen_shorts",
        "pause_screen_off",
        // SponsorBlock details (the on/off switch stays)
        "sb_contribute_key",
        "sb_user_id",
        "dearrow",
        "dearrow_contribute_key",
        "sb_enable_custom_colors",
        // Piped / LibreTube sync accounts (replaced by YouTube account sync)
        "sync_server",
        "selectAuthInstance",
        "libretube_sync_server_url",
        "login_register",
        "logout",
        "delete_account",
    )

    /** SponsorBlock's per-segment options and colors all end with these. */
    private val hiddenKeySuffixes = listOf("_category", "_color")

    /** Settings that match [hiddenKeySuffixes] but must stay visible. */
    private val visibleKeys = setOf("accent_color")

    fun applyLockedValues() {
        lockedValues.forEach { (key, value) ->
            when (value) {
                is Boolean -> PreferenceHelper.putBoolean(key, value)
                is String -> PreferenceHelper.putString(key, value)
            }
        }
    }

    fun isHidden(key: String?): Boolean {
        if (key == null) return false
        return key in hiddenKeys ||
            (key !in visibleKeys && hiddenKeySuffixes.any { key.endsWith(it) })
    }

    /**
     * Hide the settings above on a settings screen, and any category left empty.
     */
    fun hidePreferences(group: PreferenceGroup) {
        for (i in 0 until group.preferenceCount) {
            val preference: Preference = group.getPreference(i)
            if (isHidden(preference.key)) preference.isVisible = false
            if (preference is PreferenceGroup) hidePreferences(preference)
        }
        if (group is PreferenceCategory) {
            group.isVisible = group.isVisible &&
                (0 until group.preferenceCount).any { group.getPreference(it).isVisible }
        }
    }
}
