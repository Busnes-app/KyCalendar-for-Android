package org.kysecurity.calendar.core.edit

import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.core.sync.Written

/**
 * One save or deletion of one entry, as it is sent. It is kept until its outcome is known, and
 * sent again only as it is: the same [sealed] bytes are how it is recognised on the server.
 */
class Attempt(
    val calendar: String,
    val name: String,
    /** The version it changes or deletes, and its parts version; both null for a new entry. */
    val base: String?,
    val baseParts: Long?,
    /** The request and the sealed bytes in it; both null for a deletion. */
    val body: ByteArray?,
    val sealed: ByteArray?,
    /** The calendar's sync token from before the first try. Null when there was none. */
    val syncToken: String?,
    /** An earlier try had no clear answer, so it may still have worked. */
    val unanswered: Boolean = false,
) {
    init {
        require((body == null) == (sealed == null)) { "a save has both its request and its sealed bytes" }
        require((base == null) == (baseParts == null)) { "a version is an ETag and a parts version" }
        require(body != null || base != null) { "a deletion names its version" }
    }

    val deletion get() = body == null

    fun unanswered() = Attempt(calendar, name, base, baseParts, body, sealed, syncToken, unanswered = true)
}

sealed interface Outcome {
    /** The server has it, as [version]; null once it is deleted. */
    data class Done(val version: Written?) : Outcome

    /** The server doesn't have it. The same attempt may be sent again, when the person asks. */
    data object NotSaved : Outcome

    /** Another version is there. Nothing was overwritten. */
    data class Conflict(val theirs: ServerObject) : Outcome

    /** The entry was deleted elsewhere: the one being changed, or the new one after it was saved. */
    data object DeletedElsewhere : Outcome

    /** The new entry isn't there, and nothing says any more whether it ever was. Only the person decides. */
    data object CannotTell : Outcome

    /** Not known yet: look again with [EntrySaver.look], send nothing. */
    data object Unknown : Outcome

    /** The calendar isn't there for this account any more. */
    data object CalendarGone : Outcome

    /** The calendar needs a newer key. The text has to be sealed again. */
    data object KeysChanged : Outcome

    /** The server said no, for a reason of its own. */
    data class Refused(val status: Int, val code: String?) : Outcome
}

/**
 * Sends one [Attempt] and finds out what became of it. An answer that got lost is never followed
 * by another try before the server was asked what it has. It sends once for each call.
 */
class EntrySaver(private val api: SyncApi) {
    fun send(attempt: Attempt): Outcome {
        val answer = if (attempt.body != null) {
            api.putObject(attempt.calendar, attempt.name, attempt.base, attempt.body)
        } else {
            api.deleteObject(attempt.calendar, attempt.name, attempt.base, attempt.baseParts)
        }
        val no = when (answer) {
            is ApiResult.Ok -> return Outcome.Done(answer.value as? Written)
            is ApiResult.Unreachable -> return look(attempt)
            is ApiResult.Failed -> answer
        }
        // 0 was never sent. A success that can't be read, a 5xx, a 404 and a 412 leave open what is there.
        val clear = no.status == 0 || (no.status in 400..499 && no.status != 404 && no.status != 412)
        if (!clear) return look(attempt)
        // A refusal is about this try. An earlier one may have worked.
        if (attempt.unanswered) look(attempt).let { if (it != Outcome.NotSaved) return it }
        return if (no.status == 409 && no.code == ROTATE_REQUIRED) Outcome.KeysChanged else Outcome.Refused(no.status, no.code)
    }

    /** What the server has now. Changes nothing. */
    fun look(attempt: Attempt): Outcome = when (val there = api.getObject(attempt.calendar, attempt.name)) {
        is ApiResult.Ok -> when {
            attempt.sealed != null && there.value.sealed.contentEquals(attempt.sealed) -> Outcome.Done(Written(there.value.etag, there.value.partsVersion))
            attempt.base != null && there.value.etag == attempt.base -> Outcome.NotSaved
            else -> Outcome.Conflict(there.value)
        }
        is ApiResult.Failed -> if (there.notFound()) missing(attempt) else Outcome.Unknown
        is ApiResult.Unreachable -> Outcome.Unknown
    }

    /** The entry isn't there. The calendar's feed says whether the calendar is, and whether the entry ever was. */
    private fun missing(attempt: Attempt): Outcome {
        var token = attempt.syncToken
        var last: Boolean? = null // whether the entry's newest change deleted it
        val seen = mutableSetOf<String>()
        while (true) {
            val page = when (val r = api.changes(attempt.calendar, token)) {
                is ApiResult.Ok -> r.value
                is ApiResult.Unreachable -> return Outcome.Unknown
                is ApiResult.Failed -> return when {
                    r.notFound() -> Outcome.CalendarGone
                    // The feed no longer goes back that far, or the server was restored.
                    r.status == 410 -> if (attempt.base == null) Outcome.CannotTell else gone(attempt)
                    else -> Outcome.Unknown
                }
            }
            if (attempt.base != null) return gone(attempt)
            if (attempt.syncToken == null) return Outcome.CannotTell
            page.changes.lastOrNull { it.name == attempt.name }?.let { last = it.deleted }
            if (!page.hasMore) break
            if (page.changes.isEmpty() || !seen.add(page.syncToken) || seen.size >= MAX_PAGES) return Outcome.Unknown
            token = page.syncToken
        }
        return when (last) {
            null -> Outcome.NotSaved
            true -> Outcome.DeletedElsewhere
            false -> Outcome.Unknown // it arrived after the entry was asked for
        }
    }

    private fun gone(attempt: Attempt) = if (attempt.deletion) Outcome.Done(null) else Outcome.DeletedElsewhere

    /** Only the server's own word: a proxy's 404 says nothing about an entry. */
    private fun ApiResult.Failed.notFound() = status == 404 && code == NOT_FOUND

    private companion object {
        const val ROTATE_REQUIRED = "rotate_required"
        const val NOT_FOUND = "not_found"
        const val MAX_PAGES = 1000
    }
}
