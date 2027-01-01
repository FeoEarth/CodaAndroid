// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp

/** Keep preferences reachable while browsing a long list of providers and measured tiers. */
@Composable
internal fun TvSourcePicker(
    list: LazyListState,
    close: () -> Unit,
    preferences: LazyListScope.() -> Unit,
    sources: LazyListScope.() -> Unit,
) {
    val tv = LocalTvEnvironment.current
    val first = remember { FocusRequester() }
    LaunchedEffect(first) {
        withFrameNanos { }
        first.requestFocus()
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = tv.horizontalOverscan, vertical = tv.verticalOverscan)) {
        val split = maxWidth >= 660.dp
        val gap = Arrangement.spacedBy(12.dp)
        val inset = PaddingValues(4.dp, 6.dp, 4.dp, 24.dp)
        Column {
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("音源优选", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                CodaAction(close) { Text("完成") }
            }
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                if (split) {
                    LazyColumn(Modifier.fillMaxWidth(.39f).focusRequester(first).focusGroup(),
                        contentPadding = inset, verticalArrangement = gap, content = preferences)
                }
                LazyColumn(Modifier.weight(1f).then(if (split) Modifier else Modifier.focusRequester(first)).focusGroup(),
                    state = list, contentPadding = inset, verticalArrangement = gap) {
                    if (!split) preferences()
                    item("source-heading") { SettingsHeading("本曲音源与音质", Modifier.padding(start = 14.dp)) }
                    sources()
                }
            }
        }
    }
}
