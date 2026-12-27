package org.kysecurity.calendar.core.open

import org.json.JSONArray
import org.json.JSONObject
import org.kysecurity.calendar.core.sync.CalendarWrap
import org.kysecurity.calendar.core.sync.ChainKind
import org.kysecurity.calendar.core.sync.ChainRecord
import org.kysecurity.calendar.core.sync.KeyringSlot
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.WorkerKeyJson
import java.time.ZoneId
import java.util.Base64

/** Writes what the server served as the JSON the Go core takes. It checks nothing: the core does. */
object Served {
    /** `clientcore.AccountSnapshot`. [slot] only for a sign-in; without it neither wraps nor pins go in. */
    fun account(orgId: String, userId: String, slot: KeyringSlot? = null, chain: (ChainKind) -> List<ChainRecord>): ByteArray {
        val out = JSONObject().put("Org", orgId).put("Account", userId)
            .put("Bundles", records(chain(ChainKind.BUNDLE)))
            .put("Devices", records(chain(ChainKind.DEVICE)))
            .put("Slots", records(chain(ChainKind.SLOT)))
        if (slot != null) {
            out.put("Pins", JSONArray(chain(ChainKind.PINS).map { pin ->
                val seal = requireNotNull(pin.seal) { "a pins record without its seal" }
                JSONObject().put("record", base64(pin.record)).put("sealed", base64(seal.sealed)).put("account_key_version", seal.accountKeyVersion)
            }))
            out.put("AccountWrapRecord", base64(slot.accountWrapRecord)).put("AccountWrap", base64(slot.accountWrap)).put("InboxWrap", base64(slot.inboxWrap))
        }
        return out.toString().toByteArray()
    }

    /**
     * `clientcore.CollectionSnapshot`, or null when no key of the calendar is wrapped to this
     * account. A key kept from a membership that ended is left out.
     */
    fun calendar(calendar: ServerCalendar, wraps: List<CalendarWrap>, chain: List<ChainRecord>, grants: List<ChainRecord>): ByteArray? {
        val live = wraps.filter { it.calendar == calendar.id && !it.former }.sortedByDescending { it.version }
        val newest = live.firstOrNull() ?: return null
        return JSONObject().put("ID", calendar.id).put("Chain", records(chain))
            .put("WrapRecord", base64(newest.wrapRecord)).put("WrappedSeed", base64(newest.wrappedSeed))
            .put("Metadata", calendar.sealedMetadata?.let(::base64) ?: "")
            .put("Older", JSONArray(live.drop(1).map { JSONObject().put("WrapRecord", base64(it.wrapRecord)).put("WrappedSeed", base64(it.wrappedSeed)) }))
            .put("Grants", records(grants)).put("Contacts", JSONObject())
            .toString().toByteArray()
    }

    /** `clientcore.PersonalItem`. A time without a zone is read in [zone], as the views lay it out. */
    fun item(obj: ServerObject, subscribed: Boolean, zone: ZoneId): ByteArray =
        JSONObject().put("UID", obj.uid).put("Component", obj.component).put("Skeleton", obj.skeleton).put("Sealed", base64(obj.sealed))
            .put("feed", subscribed).put("worker_keys", JSONArray(WorkerKeyJson.encode(obj.workerKeys))).put("zone", zone.id)
            .toString().toByteArray()

    private fun records(chain: List<ChainRecord>) = JSONArray(chain.map { base64(it.record) })
    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
}
