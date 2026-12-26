package org.sbpf.symex.machine.syscalls

import io.ksmt.expr.KBitVec64Value
import io.ksmt.expr.KBitVec8Value
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Fault
import org.sbpf.symex.machine.SbpfApplicationGraph
import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.SbpfState
import org.sbpf.symex.machine.SbpfStepScope
import org.sbpf.symex.machine.memory.memoryModel
import org.sbpf.symex.machine.memory.readByte
import org.sbpf.symex.machine.newStep
import java.nio.charset.CharacterCodingException

private const val MAX_STRING_BYTES = 4096uL

internal fun executeSyscall(scope: SbpfStepScope, call: Exit.Syscall, graph: SbpfApplicationGraph) {
    scope.doWithState {
        when (call.name) {
            "sol_log_" -> log(call)
            else -> result = call.unsupported("unknown syscall")
        }
        if (result == null) {
            memory.stack.writeRegister(0, ctx.mkBv(0L))
            val next = call.next
            if (next == null) result = SbpfResult.Failed(Fault.ExecutionOverrun) else newStep(graph.blockEntry(next))
        }
    }
}

private fun Exit.Syscall.unsupported(reason: String) = SbpfResult.Unsupported("pc $pc: $name ($hash): $reason")

private fun SbpfState.log(call: Exit.Syscall) {
    val addr = memory.stack.readRegister<org.usvm.UBvSort>(1, ctx.bv64Sort)
    val length = (memory.stack.readRegister(2, ctx.bv64Sort) as? KBitVec64Value)?.longValue?.toULong()
    if (length == null || length > MAX_STRING_BYTES) {
        result = call.unsupported("expected a concrete length up to $MAX_STRING_BYTES")
        return
    }
    if (length == 0uL) {
        programLogs = programLogs.add("")
        return
    }
    val start = (addr as? KBitVec64Value)?.longValue?.toULong()
    if (start == null) {
        result = call.unsupported("symbolic address")
        return
    }
    val size = length.toInt()
    val region = memoryModel.layout.findRegion(start, size, store = false)
    if (region == null) {
        result = SbpfResult.AccessViolation(addr, size, store = false)
        return
    }
    val bytes = ByteArray(size)
    for (i in bytes.indices) {
        val byte = readByte(region, start + i.toULong()) as? KBitVec8Value
        if (byte == null) {
            result = call.unsupported("symbolic byte")
            return
        }
        bytes[i] = byte.byteValue
    }
    try {
        programLogs = programLogs.add(bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: CharacterCodingException) {
        result = SbpfResult.SyscallError("InvalidString")
    }
}
