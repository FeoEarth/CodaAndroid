// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
internal fun PlayerRemotePanel(model: CodaModel, separateTransport: Boolean) {
    val host = LocalPlayerRemote.current ?: return
    val target = LocalRemoteTarget.current ?: return
    val client = host.client
    val session by client.session.collectAsState()
    val route by CodaConnectRouter.state.collectAsState()
    val sameOutput = route.isRemote && route.activeTv?.deviceId == target.deviceId
    LaunchedEffect(target.deviceId) {
        if (client.session.value.activeTv == null) client.connect(target)
    }
    val notify = rememberCodaToast()
    LaunchedEffect(session.errorMessage, session.statusMessage) {
        (session.errorMessage ?: session.statusMessage)?.let {
            client.clearMessage()
            notify(it)
        }
    }
    if (!session.connected || session.activeTv?.deviceId != target.deviceId) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Text(target.tvName, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            if (session.connecting) Text("正在连接…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            else androidx.compose.material3.TextButton({ client.connect(target) }) { Text("重新连接") }
            androidx.compose.material3.TextButton({ host.devices() }) { Text("管理电视") }
        }
        return
    }
    key(target.deviceId) {
        RemoteSurface(client, session, separateTransport && sameOutput, sameOutput && model.current != null,
            onFollow = { model.switchPlaybackToTv(target, followExisting = true) },
            onDevices = { host.devices() }) {
            PlaybackProgress(model, rowHeight = 42.dp)
            PlayerTransport(model, 56.dp)
            PlayerVolume(model = model)
        }
    }
}

@Composable
internal fun RemoteSurface(
    remote: TvRemoteClient, session: TvRemoteSessionState, separateTransport: Boolean, sameOutput: Boolean,
    onFollow: () -> Unit, onDevices: () -> Unit, transport: @Composable () -> Unit,
) {
    val pb = session.playback
    var keyboard by remember(session.input.id, session.input.active) { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    if (keyboard) TvKeyboardDialog(remote, session.input) { keyboard = false }
    androidx.activity.compose.BackHandler(details && !sameOutput) { details = false }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 425.dp
        val footer = when {
            separateTransport -> 0.dp
            sameOutput && !compact -> 134.dp
            compact -> 0.dp
            else -> 100.dp
        }
        val padHeight = (maxHeight - 154.dp - footer).coerceIn(132.dp, 380.dp)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally) {
            RemoteToolbar(remote, session, onDevices, onKeyboard = { keyboard = true }, onFollow,
                onDetails = if (!sameOutput && pb.hasTrack) ({ details = !details }) else null,
                compact = compact && !separateTransport)
            if (details && !sameOutput) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PlayerButton(TvIcons.Remote, "返回遥控器") { details = false }
                    RemoteTrackInfo(pb, Modifier.weight(1f))
                    RemotePlayButton(remote, pb.playing)
                }
                if (pb.durationMs > 0) {
                    val seek = remember(pb.slotId, pb.trackId) { PlayerSliderState() }
                    PlayerSlider(seek, pb.positionMs.toFloat() / pb.durationMs, "电视播放进度", 5.dp,
                        tint = MaterialTheme.colorScheme.onSurface, height = 38.dp) {
                        remote.sendCommand("seek", mapOf("positionMs" to sliderTime(it, pb.durationMs)))
                    }
                }
                RemoteLyricsAndQueue(remote, session)
                return@Column
            }
            TvPhonePad(session.activeTv, remote::sendKey, padHeight) { key ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    PlayerButton(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "返回") { key("back") }
                    PlayerButton(Icons.Default.Home, "首页") { key("home") }
                    PlayerButton(Icons.Default.Menu, "菜单") { key("menu") }
                    PlayerButton(PlayerIcons.More, "长按确认") { key("long_center") }
                }
            }
            if (!separateTransport && !compact) {
                if (sameOutput) transport()
                else {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        RemoteTrackInfo(pb, Modifier.weight(1f).clickable(enabled = pb.hasTrack,
                            onClickLabel = "查看电视歌词与队列") { details = true })
                        if (pb.hasTrack) {
                            PlayerButton(PlayerIcons.Previous, "上一首", glyph = 18.dp) { remote.sendCommand("previous") }
                            RemotePlayButton(remote, pb.playing)
                            PlayerButton(PlayerIcons.Next, "下一首", glyph = 18.dp) { remote.sendCommand("next") }
                        }
                    }
                    RemoteVolume(remote, pb.volume, pb.volumeFixed)
                }
            }
        }
    }
}

@Composable
private fun RemoteToolbar(
    remote: TvRemoteClient, session: TvRemoteSessionState, onDevices: () -> Unit, onKeyboard: () -> Unit,
    onFollow: () -> Unit, onDetails: (() -> Unit)?, compact: Boolean,
) {
    val tv = session.activeTv
    val devices = rememberCodaMenuState("remote-target")
    val more = rememberCodaMenuState("remote-more")
    val saved by remote.savedTvs.collectAsState()
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Column(Modifier.fillMaxWidth().clickable(onClickLabel = "切换遥控设备") { devices.open() }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tv?.tvName ?: "Coda TV", Modifier.weight(1f, fill = false), fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(18.dp))
                }
                Text(session.routeTitle.ifBlank { "已连接" }, fontSize = 12.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            CodaMenu(devices, "遥控设备", alignment = Alignment.Start) {
                saved.forEach { item ->
                    CodaMenuItem(item.tvName, icon = TvIcons.Tv, selected = item.deviceId == tv?.deviceId) {
                        devices.dismiss()
                        if (item.deviceId != tv?.deviceId) remote.connect(item)
                    }
                }
                CodaMenuDivider()
                CodaMenuItem("管理电视") { devices.dismiss(); onDevices() }
            }
        }
        if (compact && session.playback.hasTrack) RemotePlayButton(remote, session.playback.playing)
        PlayerButton(TvIcons.Keyboard, "电视输入", selected = session.input.active,
            enabled = session.input.active || session.input.id.isEmpty(), onClick = onKeyboard)
        Box {
            PlayerButton(PlayerIcons.More, "电视快捷操作") { more.open() }
            CodaMenu(more, "电视快捷操作") {
                if (onDetails != null) {
                    CodaMenuItem("电视歌词与队列") { more.dismiss(); onDetails() }
                    CodaMenuItem("接管电视播放", subtitle = "暂停本机，保留电视队列") { more.dismiss(); onFollow() }
                    CodaMenuItem("随机播放", selected = session.playback.shuffle) { more.dismiss(); remote.sendCommand("shuffle") }
                    CodaMenuItem("切换循环模式") { more.dismiss(); remote.sendCommand("repeat") }
                    CodaMenuDivider()
                }
                if (compact) {
                    CodaMenuItem("上一首") { more.dismiss(); remote.sendCommand("previous") }
                    CodaMenuItem("下一首") { more.dismiss(); remote.sendCommand("next") }
                    CodaMenuItem("音量减", enabled = !session.playback.volumeFixed) { remote.sendCommand("volume", mapOf("delta" to -1)) }
                    CodaMenuItem("音量加", enabled = !session.playback.volumeFixed) { remote.sendCommand("volume", mapOf("delta" to 1)) }
                }
                CodaMenuItem("探索", Icons.Default.Search) { more.dismiss(); remote.sendCommand("navigate", mapOf("tab" to "explore")) }
                CodaMenuItem("音乐库", PlayerIcons.AlbumList) { more.dismiss(); remote.sendCommand("navigate", mapOf("tab" to "library")) }
                CodaMenuItem("封面流", PlayerIcons.CoverFlow, selected = session.coverFlow, enabled = session.coverFlowAvailable) {
                    more.dismiss(); remote.sendCommand("toggle_coverflow")
                }
                CodaMenuItem(if (session.playerExpanded) "收起播放器" else "全屏播放", enabled = session.playback.hasTrack) {
                    more.dismiss(); remote.sendCommand(if (session.playerExpanded) "close_player" else "open_player")
                }
                CodaMenuItem("全屏歌词", selected = session.pureLyrics, enabled = session.playback.hasTrack) {
                    more.dismiss(); remote.sendCommand("toggle_pure_lyrics")
                }
            }
        }
    }
}

@Composable
private fun RemoteTrackInfo(pb: TvRemotePlaybackSnapshot, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val track = remember(pb.trackId, pb.title, pb.artist, pb.album, pb.artwork) {
        Track(pb.trackId.ifBlank { "remote-np" }, pb.title, pb.artist, pb.album, artwork = pb.artwork.ifBlank { null })
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (pb.hasTrack) {
            Artwork(track = track, modifier = Modifier.size(44.dp), radius = 10.dp, pixels = 160, continuous = true)
        } else {
            Icon(PlayerIcons.Note, null, Modifier.size(44.dp).padding(9.dp), tint = colors.primary)
        }
        Column(Modifier.weight(1f)) {
            Text(if (pb.hasTrack) pb.title else "电视暂未播放", color = colors.onSurface,
                fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            val subtitle = if (pb.hasTrack) listOf(pb.artist, pb.album, pb.provider).filter(String::isNotBlank).joinToString(" · ")
                else "搜索歌曲，在电视上播放"
            Text(subtitle, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RemotePlayButton(remote: TvRemoteClient, playing: Boolean) {
    val colors = MaterialTheme.colorScheme
    IconButton(onClick = { remote.sendCommand("toggle") }) {
        Box(Modifier.size(42.dp).background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
            PlaybackGlyph(playing, 19.dp, colors.onPrimary)
        }
    }
}

@Composable
private fun RemoteVolume(remote: TvRemoteClient, volume: Float, fixed: Boolean) {
    val colors = MaterialTheme.colorScheme
    val slider = remember { PlayerSliderState() }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(enabled = !fixed, onClick = { remote.sendCommand("volume", mapOf("delta" to -1)) }) {
            Icon(TvIcons.VolumeDown, "音量减", Modifier.size(20.dp))
        }
        if (fixed) {
            Text("固定音量 · 请用电视或功放调节", Modifier.weight(1f), fontSize = 12.sp, color = colors.onSurfaceVariant)
        } else {
            PlayerSlider(slider, volume, "电视音量", 5.dp, Modifier.weight(1f), tint = colors.onSurface, height = 44.dp) {
                remote.sendCommand("volume", mapOf("level" to it.toDouble()))
            }
            Text("${(100 * slider.position(volume)).roundToInt()}%", Modifier.padding(start = 10.dp),
                fontSize = 12.sp, color = colors.onSurfaceVariant)
        }
        IconButton(enabled = !fixed, onClick = { remote.sendCommand("volume", mapOf("delta" to 1)) }) {
            Icon(TvIcons.VolumeUp, "音量加", Modifier.size(20.dp))
        }
    }
}
