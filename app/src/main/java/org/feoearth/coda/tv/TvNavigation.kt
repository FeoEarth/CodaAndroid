// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.updateTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember

/** CollectionScreen reads model state. Keep both stacks during an animated pop, then release the old detail. */
@Composable
internal fun rememberTvRouteTransition(model: CodaModel, navigation: PhoneNavigation): Transition<PhoneDestination> {
    val transition = updateTransition(navigation.current, label = "TV route content")
    val retained = remember(navigation.destinations, transition.currentState) {
        navigation.destinations.values.flatMap { it.collections }.toSet() + transition.currentState.collections
    }
    LaunchedEffect(model, retained) { model.retainCollections(retained) }
    return transition
}

/** The top navigation and remote shortcuts both open the root of the chosen tab. */
internal fun PhoneNavigation.openTvTab(target: PhoneTab): PhoneNavigation =
    replace(PhoneDestination(target)).copy(tab = target)

internal fun tvCoverFlowPageFor(destination: PhoneDestination, kind: CatalogKind): CoverFlowPage? =
    tabletCoverFlowPage(destination, kind)
