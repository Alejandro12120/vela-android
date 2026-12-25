package io.github.alejandro12120.vela.servers

import io.github.alejandro12120.vela.core.RemoteEntry

/** Permission and special bits; Kotlin has no octal literals. */
internal val ALL_MODE_BITS = "7777".toInt(8)
internal val SETUID = "4000".toInt(8)
internal val SETGID = "2000".toInt(8)
internal val STICKY = "1000".toInt(8)
internal val SPECIAL_BITS = listOf(SETUID, SETGID, STICKY)

/** Owner, group and others; read, write and execute in each. */
internal val PERMISSION_GRID = listOf("400", "040", "004").map { row ->
    val read = row.toInt(8)
    listOf(read, read shr 1, read shr 2)
}

/** Bits outside [mask] keep the value each item already has. */
data class ModeChange(val mask: Int = 0, val bits: Int = 0)

/** Accepts exactly 3 or 4 octal digits, like the Vela core. */
internal fun parseOctal(text: String): Int? =
    text.trim().takeIf { it.length in 3..4 && it.all { digit -> digit in '0'..'7' } }?.toInt(8)

/** Three digits, or four when a special bit is set. */
internal fun octalMode(mode: Int): String = (mode and ALL_MODE_BITS).toString(8).padStart(3, '0')

/** `rwxr-xr-x`, with s/S for setuid and setgid and t/T for sticky (lowercase when execute is set). */
internal fun symbolicMode(mode: Int): String = symbolicMode { mode and it != 0 }

/** A null [state] is an unknown bit, shown as `?`. */
internal fun symbolicMode(state: (Int) -> Boolean?): String = buildString {
    PERMISSION_GRID.zip(SPECIAL_BITS).forEach { (row, special) ->
        val (read, write, execute) = row
        append(when (state(read)) { true -> 'r'; false -> '-'; null -> '?' })
        append(when (state(write)) { true -> 'w'; false -> '-'; null -> '?' })
        val letter = if (special == STICKY) 't' else 's'
        val runs = state(execute)
        append(when (state(special)) {
            true -> when (runs) { true -> letter; false -> letter.uppercaseChar(); null -> '?' }
            false -> when (runs) { true -> 'x'; false -> '-'; null -> '?' }
            null -> '?'
        })
    }
}

/** `alice:staff`, `alice`, `:staff`, or null when the server reported neither. */
internal fun ownership(owner: String?, group: String?): String? = when {
    group != null -> "${owner.orEmpty()}:$group"
    else -> owner
}

/** Links show only their owner: they have no permissions of their own. */
internal fun entryMetadata(entry: RemoteEntry): String? = listOfNotNull(
    entry.mode?.takeUnless { entry.isSymlink }?.let { symbolicMode(it.toInt()) },
    ownership(entry.owner, entry.group),
).joinToString(" · ").ifEmpty { null }

/**
 * The dialog's edits, following `vela_core::permissions::Draft`: toggles change only the bits the
 * user touched, while a typed octal mode makes every bit explicit.
 */
internal data class PermissionsDraft(
    val initialMode: Int?,
    val change: ModeChange = ModeChange(),
    val typed: Boolean = false,
    val octal: String = initialMode?.let(::octalMode).orEmpty(),
    val octalInvalid: Boolean = false,
) {
    val canApply get() = !octalInvalid && change.mask != 0

    /** Null while the bit is unknown and untouched. */
    fun state(bit: Int): Boolean? = when {
        change.mask and bit != 0 -> change.bits and bit != 0
        else -> initialMode?.let { it and bit != 0 }
    }

    /** The resulting mode, or null while any bit is unknown. */
    val mode: Int?
        get() = if (initialMode == null && change.mask != ALL_MODE_BITS) null
        else (initialMode ?: 0) and ALL_MODE_BITS and change.mask.inv() or change.bits

    val symbolic get() = symbolicMode(::state)

    /** An unknown bit cycles through set and clear back to unknown, which leaves it unchanged. */
    fun toggle(bit: Int): PermissionsDraft {
        val initial = initialMode?.let { it and bit != 0 }
        val current = state(bit)
        val next = when {
            current == true -> false
            current == false && initial == null && !typed -> null
            else -> true
        }
        val mask = if (!typed && next == initial) change.mask and bit.inv() else change.mask or bit
        val bits = if (next == true) change.bits or bit else change.bits and bit.inv()
        val toggled = copy(change = ModeChange(mask, bits and mask), octalInvalid = false)
        return toggled.copy(octal = toggled.mode?.let(::octalMode).orEmpty())
    }

    fun editOctal(text: String): PermissionsDraft {
        if (text == octal) return this
        val parsed = parseOctal(text)
            // An empty field is what an unknown mode shows, not a mistake.
            ?: return copy(octal = text, octalInvalid = text.isNotBlank() || mode != null)
        return copy(change = ModeChange(ALL_MODE_BITS, parsed), typed = true, octal = text, octalInvalid = false)
    }
}
