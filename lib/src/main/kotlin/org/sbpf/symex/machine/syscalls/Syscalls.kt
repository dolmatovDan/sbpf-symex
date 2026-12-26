package org.sbpf.symex.machine.syscalls

import io.ksmt.expr.KBitVec64Value
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Fault
import org.sbpf.symex.machine.SbpfApplicationGraph
import org.sbpf.symex.machine.SbpfContext
import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.SbpfStepScope
import org.sbpf.symex.machine.check
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.newStep
import org.sbpf.symex.machine.valueOf
import org.usvm.UBvSort
import org.usvm.UExpr

internal const val MAX_STRING_BYTES = 4096uL

internal fun executeSyscall(scope: SbpfStepScope, call: Exit.Syscall, graph: SbpfApplicationGraph) {
    val invocation = Syscall(scope, call)
    if (!invocation.execute()) return
    scope.doWithState {
        memory.stack.writeRegister(0, ctx.mkBv(0L))
        val next = call.next
        if (next == null) result = SbpfResult.Failed(Fault.ExecutionOverrun) else newStep(graph.blockEntry(next))
    }
}

internal fun UExpr<UBvSort>.constant(): ULong? = (this as? KBitVec64Value)?.longValue?.toULong()

internal class Syscall(val scope: SbpfStepScope, val call: Exit.Syscall) {
    val ctx: SbpfContext = scope.calcOnState { ctx }

    fun arg(index: Int): UExpr<UBvSort> = scope.calcOnState { memory.stack.readRegister(index, ctx.bv64Sort) }

    fun unsupported(reason: String): Boolean {
        scope.doWithState { result = SbpfResult.Unsupported("pc ${call.pc}: ${call.name} (${call.hash}): $reason") }
        return false
    }

    // True only when the successful side is still live.
    fun execute(): Boolean = when (call.name) {
        "sol_log_", "sol_panic_" -> stringCall()
        "sol_log_64_" -> log(ProgramLog.Numbers((1..5).map(::arg)))
        "sol_log_pubkey" -> readBytes(arg(1), InputSpec.PUBKEY_SIZE)?.let { log(ProgramLog.Pubkey(it)) } ?: false
        "sol_memcpy_", "sol_memmove_" -> copy()
        "abort" -> fail(SbpfResult.SyscallError("Abort"))
        else -> unsupported("unknown syscall")
    }

    fun fail(error: SbpfResult): Boolean {
        scope.doWithState { result = error }
        return false
    }

    private fun log(message: ProgramLog): Boolean {
        scope.doWithState { programLogs = programLogs.add(message) }
        return true
    }

    private fun stringCall(): Boolean {
        val length = arg(2).constant() ?: return unsupported("symbolic length")
        if (length > MAX_STRING_BYTES) return unsupported("length exceeds $MAX_STRING_BYTES")
        val bytes = readBytes(arg(1), length.toInt()) ?: return false
        scope.check(ctx.validUtf8(bytes)) { result = SbpfResult.SyscallError("InvalidString") } ?: return false
        val text = ProgramLog.Text(bytes)
        if (call.name == "sol_log_") return log(text)
        val line = arg(3)
        val column = arg(4)
        return fail(
            SbpfResult.SyscallError("Panic") {
                "Panic: ${text.render(this)}:${valueOf(line)}:${valueOf(column)}"
            },
        )
    }
}
