package org.sbpf.symex.machine

import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Fault
import org.sbpf.symex.ir.Step
import org.sbpf.symex.machine.memory.STACK_SIZE

// push_frame in solana-sbpf 0.23.0 checks the incremented depth before moving r10. Our stack includes the root.
internal fun SbpfState.checkCallDepth(): Boolean {
    if (callStack.size < (STACK_SIZE / STACK_FRAME_SIZE).toInt()) return true
    result = SbpfResult.Failed(Fault.CallDepthExceeded)
    return false
}

internal fun SbpfState.enterFunction(graph: SbpfApplicationGraph, target: Step, pc: Int, next: Int?) {
    // A call at the end of .text can still fail in the callee. Overrun happens only if it returns.
    val returnSite = next?.let(graph::blockEntry) ?: Exit.Trap(pc + 1, Fault.ExecutionOverrun)
    callStack.push(graph.methodOf(target), returnSite)
    val registers = registerExprs()
    memory.stack.push(REGISTER_COUNT)
    for (i in 0..9) memory.stack.writeRegister(i, registers[i])
    val framePointer = ctx.mkBvAddExpr(registers[10], ctx.mkBv(STACK_FRAME_SIZE.toLong()))
    memory.stack.writeRegister(10, framePointer)
    newStep(target)
}

internal fun SbpfState.returnToCaller() {
    // The caller's r6–r10 are still in its frame. Only r0–r5 survive from the callee.
    val registers = memory.stack.pop()
    for (i in 0..5) memory.stack.writeRegister(i, checkNotNull(registers[i]))
    newStep(checkNotNull(callStack.pop()))
}
