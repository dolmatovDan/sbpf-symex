package org.sbpf.symex.machine.syscalls

import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.check
import org.sbpf.symex.machine.memory.copyBytes
import org.sbpf.symex.machine.valueOf
import org.usvm.UBvSort
import org.usvm.UExpr

internal fun Syscall.copy(): Boolean {
    val length = arg(3).constant() ?: return unsupported("symbolic length")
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

// No region or account space can cover a range larger than Int.MAX_VALUE (28 offset bits per slot).
private fun Syscall.writableSize(dst: UExpr<UBvSort>, length: ULong): Int? {
    if (length > Int.MAX_VALUE.toULong()) {
        fail(
            SbpfResult.SyscallError("AccessViolation") {
                "AccessViolation: store of $length bytes at 0x${valueOf(dst).toString(16)}"
            },
        )
        return null
    }
    val size = length.toInt()
    access(dst, size, store = true) ?: return null
    return size
}
