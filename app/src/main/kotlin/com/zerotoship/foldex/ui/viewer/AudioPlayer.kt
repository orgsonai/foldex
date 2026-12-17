// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.ui.viewer

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.zerotoship.foldex.R
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

/**
 * 簡易音声プレーヤー。再生/一時停止/シーク/±10秒。
 * ふだんは Media3 (ExoPlayer)。MIDI だけは ExoPlayer に音源が無いので、端末に内蔵の
 * MIDI 音源で鳴らせる [MediaPlayer] を使う。
 */
@Composable
fun AudioPlayer(file: File, name: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val player: SimpleAudioPlayer = remember {
        if (file.extension.lowercase() in PLATFORM_PLAYER_EXT) PlatformAudioPlayer(file) else ExoAudioPlayer(context, file)
    }
    DisposableEffect(Unit) { onDispose { player.release() } }

    var isPlaying by remember { mutableStateOf(false) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(player) {
        while (true) {
            isPlaying = player.isPlaying
            val d = player.durationMs
            durationMs = if (d > 0) d else 0L
            positionMs = player.positionMs.coerceAtLeast(0L)
            error = player.error
            delay(250)
        }
    }

    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier.size(160.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.Album,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
            )
        }
        Spacer(Modifier.height(24.dp))
        Text(
            name,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        error?.let {
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.audio_cannot_play, it),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(24.dp))
        Slider(
            value = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f,
            onValueChange = { f -> if (durationMs > 0) player.seekTo((f * durationMs).toLong()) },
            modifier = Modifier.fillMaxWidth(),
        )
        Box(Modifier.fillMaxWidth()) {
            Text(formatTime(positionMs), style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.CenterStart))
            Text(formatTime(durationMs), style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.CenterEnd))
        }
        Spacer(Modifier.height(16.dp))
        androidx.compose.foundation.layout.Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { player.seekTo((player.positionMs - 10_000).coerceAtLeast(0)) }) {
                Icon(Icons.Default.Replay10, contentDescription = stringResource(R.string.player_rewind_10))
            }
            IconButton(onClick = {
                if (player.isPlaying) player.pause() else player.play()
                isPlaying = !isPlaying
            }) {
                Icon(
                    if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = stringResource(if (isPlaying) R.string.player_pause else R.string.player_play),
                    modifier = Modifier.size(48.dp),
                )
            }
            IconButton(onClick = { player.seekTo(player.positionMs + 10_000) }) {
                Icon(Icons.Default.Forward10, contentDescription = stringResource(R.string.player_forward_10))
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
}

/** MediaPlayer (端末内蔵) で鳴らす拡張子。ExoPlayer に音源が無い MIDI。 */
private val PLATFORM_PLAYER_EXT = setOf("mid", "midi")

/** プレーヤーの違いを吸収する最小限の窓口。 */
private interface SimpleAudioPlayer {
    val isPlaying: Boolean
    val durationMs: Long
    val positionMs: Long
    /** 再生できなかったときの説明。問題なければ null。 */
    val error: String?
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    fun release()
}

@androidx.annotation.OptIn(UnstableApi::class)
private class ExoAudioPlayer(context: Context, file: File) : SimpleAudioPlayer {
    // 端末の「使用状況と診断情報」経由で再生の統計を渡さない (PRIVACY.md §5)。
    private val exo = ExoPlayer.Builder(context).setUsePlatformDiagnostics(false).build().apply {
        setMediaItem(MediaItem.fromUri(file.toURI().toString()))
        prepare()
        playWhenReady = true
    }
    override var error: String? = null
        private set

    init {
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = e.errorCodeName
            }
        })
    }

    override val isPlaying get() = exo.isPlaying
    override val durationMs get() = exo.duration
    override val positionMs get() = exo.currentPosition
    override fun play() = exo.play()
    override fun pause() = exo.pause()
    override fun seekTo(ms: Long) = exo.seekTo(ms)
    override fun release() = exo.release()
}

private class PlatformAudioPlayer(file: File) : SimpleAudioPlayer {
    private var prepared = false
    private var released = false
    /** 準備が終わる前に押された「再生 / 一時停止」。 */
    private var wantPlay = true
    override var error: String? = null
        private set

    private val mp = MediaPlayer().apply {
        setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        setOnPreparedListener {
            prepared = true
            if (wantPlay) it.start()
        }
        setOnErrorListener { _, what, extra ->
            error = "MediaPlayer $what/$extra"
            true
        }
        runCatching {
            setDataSource(file.absolutePath)
            prepareAsync()
        }.onFailure { error = it.message ?: it.javaClass.simpleName }
    }

    override val isPlaying get() = !released && prepared && runCatching { mp.isPlaying }.getOrDefault(false)
    override val durationMs get() = if (prepared && !released) runCatching { mp.duration.toLong() }.getOrDefault(0L) else 0L
    override val positionMs get() = if (prepared && !released) runCatching { mp.currentPosition.toLong() }.getOrDefault(0L) else 0L
    // MediaPlayer はエラー後に呼ぶと例外を投げるので、操作はすべて runCatching で包む。
    override fun play() {
        wantPlay = true
        if (prepared) runCatching { mp.start() }
    }
    override fun pause() {
        wantPlay = false
        if (prepared) runCatching { if (mp.isPlaying) mp.pause() }
    }
    override fun seekTo(ms: Long) {
        if (prepared) runCatching { mp.seekTo(ms.coerceIn(0L, durationMs).toInt()) }
    }
    override fun release() {
        released = true
        mp.release()
    }
}
