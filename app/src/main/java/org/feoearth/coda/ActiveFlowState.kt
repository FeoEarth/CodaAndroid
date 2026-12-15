package org.feoearth.coda

import android.annotation.SuppressLint
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect

/** Collects only while the UI is active, retaining the last value while its page is hidden. */
@Composable
internal fun <T> Flow<T>.collectAsStateWhile(active: Boolean, initialValue: T): State<T> {
    val source = this
    val state = remember(source) { mutableStateOf(initialValue) }
    LaunchedEffect(source, active) {
        if (active) source.collect { state.value = it }
    }
    return state
}

/** Seeds the retained state once, then collects only while visible; StateFlow replays its latest value on activation. */
@SuppressLint("StateFlowValueCalledInComposition")
@Composable
internal fun <T> StateFlow<T>.collectAsStateWhile(active: Boolean): State<T> =
    (this as Flow<T>).collectAsStateWhile(active, value)
