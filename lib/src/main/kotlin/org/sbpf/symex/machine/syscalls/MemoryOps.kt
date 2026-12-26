package org.sbpf.symex.machine.syscalls

import org.sbpf.symex.machine.SbpfContext
import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.check
import org.sbpf.symex.machine.constValue
import org.sbpf.symex.machine.memory.ByteExpr
import org.sbpf.symex.machine.memory.copyBytes
import org.sbpf.symex.machine.memory.fillBytes
import org.sbpf.symex.machine.memory.storeSymbolic
import org.usvm.UBvSort
import org.usvm.UExpr

internal fun Syscall.copy(): Boolean {
    val length = arg(3).constValue() ?: return unsupported("symbolic length")
    if (length == 0uL) return true
    val dst = arg(1)
    val src = arg(2)
    if (call.name == "sol_memcpy_") {
        // Agave rejects overlap before translating either pointer. Subtract the smaller address to avoid wrap.
        val separate = with(ctx) {
            val distance = mkIte(mkBvUnsignedGreaterExpr(dst, src), mkBvSubExpr(dst, src), mkBvSubExpr(src, dst))
            mkBvUnsignedGreaterOrEqualExpr(distance, mkBv(length.toLong(), 64u))
        }
        scope.check(separate) { result = SbpfResult.SyscallError("CopyOverlapping") } ?: return false
    }
    val size = writableSize(dst, length) ?: return false
    access(src, size) ?: return false
    if (dst != src) scope.doWithState { copyBytes(dst, src, size) }
    return true
}

internal fun Syscall.fill(): Boolean {
    val length = arg(3).constValue() ?: return unsupported("symbolic length")
    if (length == 0uL) return true
    val dst = arg(1)
    val size = writableSize(dst, length) ?: return false
    val value = arg(2)
    scope.doWithState { fillBytes(dst, value, size) }
    return true
}

// No region or account space can cover a range larger than Int.MAX_VALUE (28 offset bits per slot).
private fun Syscall.writableSize(dst: UExpr<UBvSort>, length: ULong): Int? {
    if (length > Int.MAX_VALUE.toULong()) {
        fail(SbpfResult.AccessViolation(dst, length, store = true))
        return null
    }
    val size = length.toInt()
    access(dst, size, store = true) ?: return null
    return size
}

internal fun Syscall.compare(): Boolean {
    val length = arg(3).constValue() ?: return unsupported("symbolic length")
    if (length > MAX_BYTEWISE_LENGTH) return unsupported("length exceeds $MAX_BYTEWISE_LENGTH")
    val size = length.toInt()
    val left = readRange(arg(1), size) ?: return false
    val right = readRange(arg(2), size) ?: return false
    val dst = arg(4)
    access(dst, Int.SIZE_BYTES, store = true) ?: return false
    val aligned = with(ctx) { mkEq(mkBvAndExpr(dst, mkBv(3, 64u)), mkBv(0, 64u)) }
    scope.check(aligned) { result = SbpfResult.SyscallError("UnalignedPointer") } ?: return false
    val difference = ctx.firstDifference(bytes(left, size), bytes(right, size), 0, size)
    scope.doWithState { storeSymbolic(dst, difference) }
    return true
}

// Combining adjacent chunks keeps the ITE depth logarithmic even when all bytes are symbolic.
private fun SbpfContext.firstDifference(
    left: List<ByteExpr>,
    right: List<ByteExpr>,
    from: Int,
    end: Int,
): UExpr<UBvSort> {
    if (from == end) return mkBv(0, 32u)
    if (from + 1 == end) {
        return mkBvSubExpr(mkBvZeroExtensionExpr(24, left[from]), mkBvZeroExtensionExpr(24, right[from]))
    }
    val mid = (from + end) / 2
    val first = firstDifference(left, right, from, mid)
    val second = firstDifference(left, right, mid, end)
    return mkIte(mkEq(first, mkBv(0, 32u)), second, first)
}
