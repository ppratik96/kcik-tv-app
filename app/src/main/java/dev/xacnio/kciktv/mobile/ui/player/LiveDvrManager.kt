/**
 * File: LiveDvrManager.kt
 *
 * Description: Manages Live DVR (Digital Video Recorder) functionality for live streams.
 * It enables pausing, rewinding, and seeking within a live broadcast by switching between
 * real-time and DVR playback URLs, and handles the "Return to Live" logic.
 *
 * Author: Xacnio
 *
 */
package dev.xacnio.kciktv.mobile.ui.player

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import dev.xacnio.kciktv.mobile.MobilePlayerActivity
import dev.xacnio.kciktv.R
import dev.xacnio.kciktv.shared.data.repository.ChannelRepository
import kotlinx.coroutines.launch
import dev.xacnio.kciktv.mobile.ui.player.VodManager

class LiveDvrManager(
    private val activity: MobilePlayerActivity,
    private val repository: ChannelRepository
) {
    companion object {
        // Amazon IVS SDK treats seekTo(0L) on live/DVR HLS playlists (no EXT-X-ENDLIST)
        // as a sentinel for "jump to live edge" (HlsSource::getLiveSequenceNumber).
        // Seeking to 250ms bypasses that sentinel, selects segment #0, and displays as 00:00.
        const val LIVE_DVR_MIN_SEEK_MS = 250L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rewindAccumulator = 0
    
    // Internal runnable for rewind processing
    private val rewindRunnable = Runnable {
        if (activity.ivsPlayer != null) {
            val seekAmount = rewindAccumulator * 1000L
            val currentPos = activity.ivsPlayer?.position ?: 0L
            val targetPos = (currentPos - seekAmount).coerceAtLeast(LIVE_DVR_MIN_SEEK_MS)
            
            activity.ivsPlayer?.seekTo(targetPos)
        }
        rewindAccumulator = 0
    }

    private var pendingSeekPosition: Long? = null
    private var pendingSeekPercentage: Int? = null
    private var pendingRewindSeconds: Int = 0

    fun hasPendingSeek(): Boolean {
        return pendingSeekPosition != null || pendingSeekPercentage != null || pendingRewindSeconds > 0
    }

    fun clearPendingSeek() {
        pendingSeekPosition = null
        pendingSeekPercentage = null
        pendingRewindSeconds = 0
    }

    fun handleRewindRequest(seekPercentage: Int? = null, seekPositionMs: Long? = null) {
        val vodManager = activity.vodManager
        val dvrPlaybackUrl = activity.dvrPlaybackUrl
        val currentStreamUrl = activity.currentStreamUrl
        
        // Only trigger DVR switch logic for LIVE mode
        val currentMode = vodManager.currentPlaybackMode
        val isLiveMode = currentMode == VodManager.PlaybackMode.LIVE
        
        if (seekPositionMs != null) {
            pendingSeekPosition = seekPositionMs.coerceAtLeast(0L)
            pendingSeekPercentage = null
            pendingRewindSeconds = 0
        } else if (seekPercentage != null) {
            val clampedPct = seekPercentage.coerceIn(0, 100)
            pendingSeekPercentage = clampedPct
            pendingRewindSeconds = 0
            val start = activity.playbackStatusManager.streamCreatedAtMillis
            if (start != null) {
                val total = (System.currentTimeMillis() - start).coerceAtLeast(0L)
                pendingSeekPosition = (total * clampedPct) / 100L
            } else {
                pendingSeekPosition = null
            }
        }
        
        Log.d("LiveDvrManager", "Rewind Request: isLiveMode=$isLiveMode, dvrPlaybackUrl=${dvrPlaybackUrl != null}, seekPos=$seekPositionMs, seekPct=$seekPercentage")

        // If we have a DVR URL but are not using it yet, switch first.
        if (isLiveMode && dvrPlaybackUrl != null && currentStreamUrl != dvrPlaybackUrl) {
            // If triggered by button (null percentage and null pos), queue a 20s rewind (safer buffer)
            if (seekPercentage == null && seekPositionMs == null) {
                pendingRewindSeconds = 20
                pendingSeekPosition = null
                pendingSeekPercentage = null
            }
            Toast.makeText(activity, activity.getString(R.string.dvr_mode_activating), Toast.LENGTH_SHORT).show()
            
            // Switch to DVR URL
            activity.currentStreamUrl = dvrPlaybackUrl
            
            // Never seek to live edge when we have an explicit rewind or seek target (e.g. 0:00)
            activity.shouldSeekToLiveEdge = !hasPendingSeek()
            activity.currentDvrTitle = activity.currentChannel?.title ?: activity.binding.infoStreamTitle.text.toString()

            try {
                // Disable Low Latency & RebufferToLive for DVR so IVS stays at the requested seek position
                activity.ivsPlayer?.setLiveLowLatencyEnabled(false)
                activity.ivsPlayer?.setRebufferToLive(false)
                activity.ivsPlayer?.load(android.net.Uri.parse(dvrPlaybackUrl))
                activity.ivsPlayer?.play()

                // Show controls (but not seekbar in theatre mode)
                if (!activity.fullscreenToggleManager.isTheatreMode) {
                    activity.binding.playerSeekBar.visibility = View.VISIBLE
                }
                activity.binding.playerSeekBar.isEnabled = true
                activity.binding.rewindButton.visibility = View.VISIBLE
                activity.binding.rewindButton.isEnabled = true
                activity.binding.forwardButton.visibility = View.VISIBLE
                activity.binding.forwardButton.isEnabled = true
                
                activity.revealOverlay()
                
            } catch (e: Exception) {
                Log.e("LiveDvrManager", "Failed to load DVR url", e)
                Toast.makeText(activity, activity.getString(R.string.error_occurred), Toast.LENGTH_SHORT).show()
                activity.shouldSeekToLiveEdge = false
                clearPendingSeek()
            }
        } else if (isLiveMode && dvrPlaybackUrl == null) {
            // DVR not available for this stream
            clearPendingSeek()
            Toast.makeText(activity, activity.getString(R.string.dvr_not_available), Toast.LENGTH_SHORT).show()
        } else if (seekPositionMs != null || seekPercentage != null) {
            // Already in DVR mode with an explicit seek target — apply directly
            applyPendingSeekIfReady()
            activity.revealOverlay()
        } else {
            // Already in DVR mode OR normal live mode (rewind button -10s tap)
            // Accumulate seek time
            rewindAccumulator += 10
            
            // Cancel pending seek
            mainHandler.removeCallbacks(rewindRunnable)
            
            // Show feedback
            activity.showSeekAnimation(-10)
            
            // Reset overlay timer
            activity.revealOverlay()
            
            // Schedule actual seek
            mainHandler.postDelayed(rewindRunnable, 600)
        }
    }

    fun returnToLive() {
        val channel = activity.currentChannel ?: return
        clearPendingSeek()
        
        Toast.makeText(activity, activity.getString(R.string.returning_to_live), Toast.LENGTH_SHORT).show()
        
        // Set flag to bypass VOD checks during transition
        activity.isReturningToLive = true
        activity.shouldSeekToLiveEdge = true
        
        // activity.binding.playerSeekBar.visibility = View.GONE (Don't hide if we want it visible)
        // Adjust button visibility if needed, but play/pause overlay handles most.
        // We keep buttons visible if they should apply to live (like rewind)
        activity.binding.rewindButton.visibility = View.VISIBLE
        
        // Fetch fresh channel data and reload stream
        activity.lifecycleScope.launch {
            try {
                // Get fresh channel data with updated playback URL
                val result = repository.getChannelDetails(channel.slug)
                
                result.onSuccess { freshChannelDetail ->
                    activity.runOnUiThread {
                        val freshPlaybackUrl = freshChannelDetail.playbackUrl
                        
                        if (!freshPlaybackUrl.isNullOrEmpty()) {
                            // Update current stream URL FIRST (before loading)
                            activity.currentStreamUrl = freshPlaybackUrl
                            
                            // Also update the channel's playback URL
                            activity.currentChannel = channel.copy(playbackUrl = freshPlaybackUrl)
                            
                            // Load the fresh live stream URL
                            try {
                                // Re-enable Low Latency for Live
                                activity.ivsPlayer?.setRebufferToLive(true)
                                activity.ivsPlayer?.setLiveLowLatencyEnabled(true)
                                activity.ivsPlayer?.load(android.net.Uri.parse(freshPlaybackUrl))
                                activity.ivsPlayer?.play()
                                
                                // Reset flag after successful load
                                mainHandler.postDelayed({
                                    activity.isReturningToLive = false
                                    // Force update UI to hide VOD controls
                                    activity.updateSeekBarProgress()
                                }, 2000)
                                
                            } catch (e: Exception) {
                                Log.e("LiveDvrManager", "Failed to load fresh URL", e)
                                activity.isReturningToLive = false
                                Toast.makeText(activity, activity.getString(R.string.error_format, e.message), Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            Log.e("LiveDvrManager", "Fresh playback URL is null or empty")
                            activity.isReturningToLive = false
                            Toast.makeText(activity, activity.getString(R.string.live_url_not_found), Toast.LENGTH_SHORT).show()
                        }
                    }
                }.onFailure { error ->
                    Log.e("LiveDvrManager", "Failed to fetch fresh channel data", error)
                    activity.runOnUiThread {
                        activity.isReturningToLive = false
                        // Fallback: try with existing URL
                        if (!channel.playbackUrl.isNullOrEmpty()) {
                            activity.currentStreamUrl = channel.playbackUrl
                            try {
                                activity.ivsPlayer?.setRebufferToLive(true)
                                activity.ivsPlayer?.setLiveLowLatencyEnabled(true)
                                activity.ivsPlayer?.load(android.net.Uri.parse(channel.playbackUrl))
                                activity.ivsPlayer?.play()
                            } catch (e: Exception) {
                                Log.e("LiveDvrManager", "Failed to load fallback URL", e)
                                Toast.makeText(activity, activity.getString(R.string.error_format, e.message), Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            Toast.makeText(activity, activity.getString(R.string.live_url_not_found), Toast.LENGTH_SHORT).show()
                        }
                }
            }
        } catch (e: Exception) {
                Log.e("LiveDvrManager", "Exception while returning to live", e)
                activity.runOnUiThread {
                    Toast.makeText(activity, activity.getString(R.string.error_format, e.message), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun onPlayerPlaying() {
        applyPendingSeekIfReady()
    }

    fun onPlayerReadyOrDurationChanged() {
        applyPendingSeekIfReady()
    }

    private fun applyPendingSeekIfReady() {
        val player = activity.ivsPlayer ?: return
        val dvrUrl = activity.dvrPlaybackUrl
        val loadedPath = player.path
        if (!dvrUrl.isNullOrBlank() && !loadedPath.isNullOrBlank() && loadedPath != dvrUrl) {
            return
        }
        val duration = player.duration
        if (duration <= 0L) return

        // Handle Rewind Button Logic (DVR Switch)
        if (pendingRewindSeconds > 0) {
            activity.shouldSeekToLiveEdge = false
            val seekPos = (duration - (pendingRewindSeconds * 1000L)).coerceAtLeast(LIVE_DVR_MIN_SEEK_MS)
            player.seekTo(seekPos)
            pendingRewindSeconds = 0
            pendingSeekPosition = null
            pendingSeekPercentage = null
            mainHandler.postDelayed({ activity.updateSeekBarProgress() }, 200)
            return
        }

        val targetPos = when {
            pendingSeekPosition != null -> pendingSeekPosition!!
            pendingSeekPercentage != null -> (duration * pendingSeekPercentage!!) / 100L
            else -> null
        }

        if (targetPos != null) {
            activity.shouldSeekToLiveEdge = false
            val maxSeek = (duration - 1_000L).coerceAtLeast(LIVE_DVR_MIN_SEEK_MS)
            val clamped = targetPos.coerceIn(LIVE_DVR_MIN_SEEK_MS, maxSeek)
            Log.d("LiveDvrManager", "Applying pending DVR seek: target=$clamped ms (duration=$duration ms)")
            player.seekTo(clamped)
            pendingSeekPosition = null
            pendingSeekPercentage = null
            mainHandler.postDelayed({ activity.updateSeekBarProgress() }, 200)
        }
    }
}
