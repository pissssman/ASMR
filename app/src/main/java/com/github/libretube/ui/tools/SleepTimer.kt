package com.github.libretube.ui.tools

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.format.DateUtils
import androidx.media3.common.C
import com.github.libretube.R
import com.github.libretube.helpers.BackgroundHelper
import com.github.libretube.helpers.ContextHelper
import com.github.libretube.ui.base.BaseActivity
import com.google.android.material.snackbar.Snackbar
import java.util.Timer
import kotlin.concurrent.scheduleAtFixedRate
import kotlin.math.pow

object SleepTimer {
    private const val TIMER_DELAY = 500L // 500ms for smoother fade out
    // ASMR fork: a long, gentle fade instead of upstream's 10 seconds
    private const val FADE_OUT_START_SECONDS = 60L
    private const val SNACKBAR_START_SECONDS = 5L
    private const val MAX_VOLUME = 1.0f
    private const val CLOSE_DELAY = 500L // Pause before closing

    // ASMR fork: when the set time is up, let the current video finish before fading out,
    // but never wait longer than this (ASMR videos are often hours long)
    private const val MAX_FINISH_VIDEO_MINUTES = 30L

    // stop this long before the video's end so autoplay doesn't start the next one
    private const val VIDEO_END_MARGIN_MILLIS = 1500L

    // how often to re-check the video's position while waiting for it to finish
    private const val RESYNC_EVERY_TICKS = 10

    @Volatile
    var timeLeftMillis: Long = 0L
        private set

    /** True once the set time is up and the timer is waiting for the current video to end. */
    var isFinishingVideo: Boolean = false
        private set
    private var finishVideoDeadlineMillis = 0L
    private var ticksSinceResync = 0
    private var timer: Timer? = null
    private var snackBar: Snackbar? = null
    private val handler = Handler(Looper.getMainLooper())


    /**
     * Start the sleep timer that will close the app after the specified delay
     *
     * @param context This must not be the applicationContext, but an activity context!
     * @param delayInMinutes The delay in minutes before the timer ends
     */
    fun start(context: Context, delayInMinutes: Long) {
        if (delayInMinutes == 0L) return

        // Stop any existing timer first
        stop(context)

        timeLeftMillis = delayInMinutes * DateUtils.MINUTE_IN_MILLIS

        timer = Timer()
        timer?.scheduleAtFixedRate(TIMER_DELAY, TIMER_DELAY) {
            onTimerTick(context)
        }
    }

    /**
     * Stop the sleep timer and restore volume to maximum
     */
    fun stop(context: Context) {
        cleanup()
        handler.post {
            BackgroundHelper.setVolume(context, MAX_VOLUME)
        }
    }


    private fun onTimerTick(context: Context) {
        timeLeftMillis -= TIMER_DELAY

        if (!isFinishingVideo && timeLeftMillis <= 0) {
            // the set time is up: wait for the current video to finish
            isFinishingVideo = true
            finishVideoDeadlineMillis = MAX_FINISH_VIDEO_MINUTES * DateUtils.MINUTE_IN_MILLIS
            // fall back to the normal fade if the video's end can't be read
            timeLeftMillis = FADE_OUT_START_SECONDS * DateUtils.SECOND_IN_MILLIS
            resyncWithVideoEnd(context)
        } else if (isFinishingVideo && ++ticksSinceResync >= RESYNC_EVERY_TICKS) {
            // the listener may have seeked, paused or changed speed
            resyncWithVideoEnd(context)
        }
        if (isFinishingVideo) finishVideoDeadlineMillis -= TIMER_DELAY
        val secondsLeft = timeLeftMillis / DateUtils.SECOND_IN_MILLIS
        val fadeOutDuration = FADE_OUT_START_SECONDS * DateUtils.SECOND_IN_MILLIS

        // Smooth fade out during the last FADE_OUT_START_SECONDS
        if (timeLeftMillis > 0 && timeLeftMillis <= fadeOutDuration) {
            val progress = (timeLeftMillis / fadeOutDuration.toFloat()).coerceIn(0f, 1f)
            val volume = progress.pow(2.0f) // Quadratic curve for natural fade
            handler.post {
                BackgroundHelper.setVolume(context, volume)
            }
        }

        // Update snackbar only on whole seconds to avoid excessive UI updates
        val isWholeSecond = timeLeftMillis % DateUtils.SECOND_IN_MILLIS == 0L
        if (secondsLeft in 1..SNACKBAR_START_SECONDS && isWholeSecond) {
            val activity = ContextHelper.tryUnwrapActivity<BaseActivity>(context)?.takeIf {
                !it.isFinishing && !it.isDestroyed
            }
            if (activity != null) {
                handler.post {
                    showOrUpdateSnackBar(activity)
                }
            }
        }

        // Close app with a pause after fade out completes
        if (timeLeftMillis <= 0) {
            handler.post {
                BackgroundHelper.setVolume(context, 0.0f)
            }
            handler.postDelayed({
                closeApp(context)
            }, CLOSE_DELAY)
        }
    }


    /**
     * Point the countdown at the end of the current video, so the fade-out
     * ends right as the video does. Capped by [MAX_FINISH_VIDEO_MINUTES].
     */
    private fun resyncWithVideoEnd(context: Context) {
        ticksSinceResync = 0
        handler.post {
            BackgroundHelper.startCurrentMediaService(context) { controller ->
                try {
                    val duration = controller.duration
                    if (duration == C.TIME_UNSET || controller.isCurrentMediaItemLive) {
                        return@startCurrentMediaService
                    }
                    val speed = controller.playbackParameters.speed.coerceAtLeast(0.1f)
                    val videoLeft = ((duration - controller.currentPosition) / speed).toLong() -
                        VIDEO_END_MARGIN_MILLIS
                    // keep the timer running if the timer was stopped meanwhile
                    if (isFinishingVideo) {
                        val newTimeLeft = videoLeft
                            .coerceAtMost(finishVideoDeadlineMillis)
                            .coerceAtLeast(TIMER_DELAY)
                        // keep it on the tick grid so the countdown snackbar still shows
                        timeLeftMillis = newTimeLeft / TIMER_DELAY * TIMER_DELAY
                        // undo any fade that started before the video's end was known
                        if (timeLeftMillis > FADE_OUT_START_SECONDS * DateUtils.SECOND_IN_MILLIS) {
                            controller.volume = MAX_VOLUME
                        }
                    }
                } finally {
                    controller.release()
                }
            }
        }
    }

    private fun showOrUpdateSnackBar(activity: BaseActivity) {
        val secondsLeft = timeLeftMillis / DateUtils.SECOND_IN_MILLIS
        val message = "${activity.getString(R.string.take_a_break)}: $secondsLeft"

        if (snackBar?.isShownOrQueued == true) {
            snackBar?.setText(message)
        } else {
            snackBar = Snackbar.make(
                activity.window.decorView.rootView,
                message,
                Snackbar.LENGTH_INDEFINITE
            ).setAction(R.string.cancel) {
                stop(activity)
            }
            snackBar?.show()
        }
    }

    private fun closeApp(context: Context) {
        val activity = context.let { ContextHelper.tryUnwrapActivity<BaseActivity>(it) }

        activity?.finishAffinity()
        activity?.finish()
        Process.killProcess(Process.myPid())
    }

    private fun cleanup() {
        handler.removeCallbacksAndMessages(null)
        handler.post {
            snackBar?.dismiss()
            snackBar = null
        }

        timer?.cancel()
        timer = null
        timeLeftMillis = 0L
        isFinishingVideo = false
        finishVideoDeadlineMillis = 0L
        ticksSinceResync = 0
    }
}
