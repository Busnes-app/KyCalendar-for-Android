package org.kysecurity.calendar

import org.kysecurity.calendar.core.view.SkeletonExpander
import org.kysecurity.calendar.gocore.mobile.Mobile
import java.time.Instant
import java.time.ZoneId

/** [SkeletonExpander] through the Go core AAR: the server's own recurrence engine (design §3.1). */
object GoCoreExpander : SkeletonExpander {
    override fun expand(skeleton: ByteArray, from: Instant, to: Instant, zone: ZoneId, self: String): String =
        String(Mobile.expandSkeleton(skeleton, from.toEpochMilli(), to.toEpochMilli(), zone.id, self), Charsets.UTF_8)
}
