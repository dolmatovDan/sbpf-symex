package org.sbpf.symex.machine.syscalls

import io.ksmt.utils.asExpr
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.check
import org.sbpf.symex.machine.constValue
import org.sbpf.symex.machine.memory.ByteExpr
import org.sbpf.symex.machine.memory.MemoryRegion
import org.sbpf.symex.machine.memory.accessCondition
import org.sbpf.symex.machine.memory.loadSymbolic
import org.sbpf.symex.machine.memory.memoryModel
import org.sbpf.symex.machine.memory.readByte
import org.usvm.UBvSort
import org.usvm.UExpr

// On a live path, the entire range has been checked. The region is known only for a constant pointer.
internal class CheckedRange(val address: UExpr<UBvSort>, val region: MemoryRegion?, val size: Int)

internal fun Syscall.access(address: UExpr<UBvSort>, size: Int, store: Boolean = false): CheckedRange? {
    val layout = scope.calcOnState { memoryModel.layout }
    val start = address.constValue()
    val violation = SbpfResult.AccessViolation(address, size, store)
    if (start != null) {
        val region = layout.findRegion(start, size, store)
        if (region != null) return CheckedRange(address, region, size)
        if (store && layout.isGrowth(start, size)) {
            unsupported("growing account data")
        } else {
            scope.doWithState { result = violation }
        }
        return null
    }
    if (store) {
        val growth = layout.growthCondition(ctx, address, size)
        scope.check(ctx.mkNot(growth)) {
            result = unsupportedResult("growing account data")
        } ?: return null
    }
    val valid = layout.accessCondition(ctx, address, size, store)
    // Keep distinct account errors on separate paths while allowing more checks on the live side.
    for (space in layout.accountSpaceConditions(ctx, address, size, store).values) {
        scope.check(ctx.mkOr(valid, ctx.mkNot(space))) { result = violation } ?: return null
    }
    scope.check(valid) { result = violation } ?: return null
    return CheckedRange(address, null, size)
}

internal fun Syscall.readBytes(address: UExpr<UBvSort>, size: Int): List<ByteExpr>? {
    val range = readRange(address, size) ?: return null
    return bytes(range)
}

internal fun Syscall.readRange(address: UExpr<UBvSort>, size: Int): CheckedRange? =
    if (size == 0) CheckedRange(address, null, size) else access(address, size)

internal fun Syscall.bytes(range: CheckedRange): List<ByteExpr> {
    val address = range.address
    return scope.calcOnState {
        if (range.region != null) {
            val start = requireNotNull(address.constValue())
            List(range.size) { readByte(range.region, start + it.toULong()) }
        } else {
            List(range.size) {
                val byte = loadSymbolic(ctx.mkBvAddExpr(address, ctx.mkBv(it.toLong(), 64u)), Width.W8)
                ctx.mkBvExtractExpr(7, 0, byte).asExpr(ctx.bv8Sort)
            }
        }
    }
}
