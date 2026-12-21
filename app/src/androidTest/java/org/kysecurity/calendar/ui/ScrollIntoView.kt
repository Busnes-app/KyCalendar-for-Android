package org.kysecurity.calendar.ui

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.performScrollTo

/**
 * Scrolls the node into view when a scrolling ancestor holds it. Where its row fits, as the view
 * picker does at 1x on 360 dp, nothing scrolls and the node is already in view, so this leaves it.
 */
internal fun SemanticsNodeInteraction.scrollIntoView(): SemanticsNodeInteraction {
    if (hasAnyAncestor(hasScrollAction()).matches(fetchSemanticsNode())) performScrollTo()
    return this
}
