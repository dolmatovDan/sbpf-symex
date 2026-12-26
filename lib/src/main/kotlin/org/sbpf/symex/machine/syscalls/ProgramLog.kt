package org.sbpf.symex.machine.syscalls

import org.sbpf.symex.machine.SbpfContext
import org.sbpf.symex.machine.SbpfState
import org.sbpf.symex.machine.byteValue
import org.sbpf.symex.machine.memory.ByteExpr
import org.usvm.UBoolExpr

// Capture terms at the call site and evaluate them only in the model of the finished path.
class ProgramLog(private val bytes: List<ByteExpr>) {
    fun render(state: SbpfState): String =
        ByteArray(bytes.size) { state.byteValue(bytes[it]) }.decodeToString(throwOnInvalidSequence = true)
}

// A continuation is required exactly one, two or three bytes after a suitable lead.
// The four special second-byte bounds exclude overlong forms, surrogates and values above U+10FFFF.
internal fun SbpfContext.validUtf8(bytes: List<ByteExpr>): UBoolExpr {
    fun inRange(i: Int, low: Int, high: Int): UBoolExpr {
        val byte = bytes.getOrNull(i) ?: return falseExpr
        return mkAnd(
            mkBvUnsignedGreaterOrEqualExpr(byte, mkBv(low.toByte())),
            mkBvUnsignedLessOrEqualExpr(byte, mkBv(high.toByte())),
        )
    }

    fun continuation(i: Int) = mkOr(
        inRange(i - 1, 0xc2, 0xf4),
        inRange(i - 2, 0xe0, 0xf4),
        inRange(i - 3, 0xf0, 0xf4),
    )

    val valid = bytes.indices.map { i ->
        mkAnd(
            mkOr(inRange(i, 0, 0xbf), inRange(i, 0xc2, 0xf4)),
            mkEq(inRange(i, 0x80, 0xbf), continuation(i)),
            mkImplies(inRange(i, 0xe0, 0xe0), inRange(i + 1, 0xa0, 0xbf)),
            mkImplies(inRange(i, 0xed, 0xed), inRange(i + 1, 0x80, 0x9f)),
            mkImplies(inRange(i, 0xf0, 0xf0), inRange(i + 1, 0x90, 0xbf)),
            mkImplies(inRange(i, 0xf4, 0xf4), inRange(i + 1, 0x80, 0x8f)),
        )
    }
    return mkAnd(mkAnd(valid), mkNot(continuation(bytes.size)))
}
