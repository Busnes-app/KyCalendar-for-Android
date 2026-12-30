package org.kysecurity.calendar.core.open

import org.json.JSONObject

/**
 * Stands in for the Go core, whose own tests hold what it checks. [state] is what the server serves
 * as the account's and calendars' heads; the core refuses a floor above it.
 */
class FakeCore : CalendarCore {
    var state = 1
    val refused = mutableMapOf<String, Refusal>()
    val names = mutableMapOf<String, String>()
    var unlockFails = false
    var openObject: (JSONObject) -> String = { """{"title":"Title ${it.getString("UID")}","notes":"","location":"","alone":false}""" }
    val served = mutableListOf<JSONObject>()

    /** The very arrays the app handed over. Left as they are: zeroing them is the app's part too. */
    val secrets = mutableListOf<ByteArray>()
    val payloads = mutableListOf<ByteArray>()
    var openHandles = 0

    /** The calendars it was asked to open, as served. */
    val asked = mutableListOf<JSONObject>()
    var keptOpened = 0

    /** Called while an account is being opened from kept keys. */
    var during: () -> Unit = {}

    val writers = mutableListOf<NewWriter>()

    /** What was sealed, in words. */
    val sealed = mutableListOf<String>()

    /** The bytes that come out instead of those words. */
    var sealedAs: ByteArray? = null
    val writeRefusals = mutableMapOf<String, String>()
    var refusesWriter = false

    private fun toSign(what: String) = object : ToSign {
        override val message = what.toByteArray()
        override fun signed(signature: ByteArray) = "$what, signed ${String(signature)}".toByteArray()
    }

    override fun writeToSign(request: ByteArray, body: ByteArray, nowMs: Long) =
        toSign(JSONObject(String(request)).let { r -> "${r.getString("method")} ${r.getString("path")} by ${r.getString("binding")}: ${String(body)} at $nowMs" })

    override fun unlock(served: ByteArray, payload: ByteArray, writer: NewWriter?): FreshAccount {
        writer?.let(writers::add)
        this.served += JSONObject(String(served))
        payloads += payload.copyOf()
        secrets += payload
        if (unlockFails) throw CoreRefused(Refusal.FAILED)
        openHandles++
        return object : FreshAccount {
            val opened = mutableListOf<String>()
            override val address = "mailto:me@example.com"
            override val safetyNumber = "12345 67890"
            override fun openCalendar(served: ByteArray) = calendar(served).also { opened += JSONObject(String(served)).getString("ID") }
            override fun registration(): ToSign {
                if (writer == null || refusesWriter) throw CoreRefused(Refusal.FAILED)
                return toSign("take ${String(writer.publicKey)} for ${writer.binding}")
            }
            override fun keep(floor: ByteArray): KeptRecords {
                check(floor)
                return KeptRecords("state $state".toByteArray(), "keys of $opened".toByteArray().also(secrets::add))
            }
            override fun close() { openHandles-- }
        }
    }

    override fun openKept(served: ByteArray, floor: ByteArray, keys: ByteArray): KeptAccount {
        this.served += JSONObject(String(served))
        secrets += keys
        check(String(keys).startsWith("keys of ")) { "not the kept keys" }
        check(floor)
        during()
        openHandles++
        keptOpened++
        return object : KeptAccount {
            private var closed = false
            override fun openCalendar(served: ByteArray) = calendar(served)
            override fun floor() = "state $state".toByteArray()
            override fun close() { if (!closed) openHandles--; closed = true }
        }
    }

    private fun check(floor: ByteArray) {
        if (floor.isNotEmpty() && String(floor).removePrefix("state ").toInt() > state) throw CoreRefused(Refusal.ACCOUNT)
    }

    private fun calendar(served: ByteArray): OpenCalendar {
        val row = JSONObject(String(served)).also(asked::add)
        val id = row.getString("ID")
        refused[id]?.let { throw CoreRefused(it) }
        return object : OpenCalendar {
            override fun name() = names[id] ?: "Calendar $id"
            override fun openObject(served: ByteArray) = this@FakeCore.openObject(JSONObject(String(served))).toByteArray()
            override fun writeRefusal() = writeRefusals[id].orEmpty()
            private fun seal(what: String) = SealedParts("{}", sealedAs ?: what.toByteArray()).also { sealed += what }
            override fun sealNew(component: String, uid: String, fields: ByteArray, nowMs: Long) = seal("new $component $uid ${String(fields)}")
            override fun sealEdit(component: String, served: ByteArray, edit: ByteArray, zone: String, nowMs: Long) =
                seal("edit $component ${JSONObject(String(served)).getJSONArray("late")} ${String(edit)}")
            override fun sealWithout(served: ByteArray, recurrenceId: String, nowMs: Long) =
                if (recurrenceId == "last") null else seal("without $recurrenceId")
            override fun close() = Unit
        }
    }
}

/** Keys whose signature says which one made it. */
class MemorySigningKeys : SigningKeys {
    val names = mutableSetOf<String>()
    var locked = false
    var deleteFails = false
    override fun names(prefix: String) = names.filter { it.startsWith(prefix) }
    override fun create(name: String): ByteArray {
        names += name
        return "public $name".toByteArray()
    }
    override fun sign(name: String, message: ByteArray): ByteArray {
        check(!locked && name in names)
        return "by $name".toByteArray()
    }
    override fun delete(name: String) {
        check(!deleteFails)
        names -= name
    }
}

/** The files of every account, as the phone holds them. */
class MemoryAccounts {
    val keys = MemoryKeys()
    val floors = mutableMapOf<String, MemoryRecordFile>()
    val secrets = mutableMapOf<String, MemoryRecordFile>()
    fun floorFile(storeId: String) = floors.getOrPut(storeId) { MemoryRecordFile() }
    fun keysFile(storeId: String) = secrets.getOrPut(storeId) { MemoryRecordFile() }
    fun of(storeId: String) = CalendarKeys(
        SealedRecord("floor.$storeId.", floorFile(storeId), keys),
        SealedRecord("keys.$storeId.", keysFile(storeId), keys),
    )
}

class FakePhone(override var secure: Boolean = true, override var locked: Boolean = false) : PhoneLock
