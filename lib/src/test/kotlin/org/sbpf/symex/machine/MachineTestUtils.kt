package org.sbpf.symex.machine

import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.result.PathResult

// Running hand-built IR in machine tests.

// A program id that is not all zeros, so that reading it is distinguishable from reading nothing.
val PROGRAM_ID = ByteArray(32) { (it + 1).toByte() }

// Input with concrete instruction data and no accounts.
fun input(vararg ix: Int, programId: ByteArray = PROGRAM_ID) =
    InputSpec(programId, BytesMode.Concrete(ix.map { it.toByte() }.toByteArray()))

// The only path of a program with known inputs; the trace is always recorded.
fun pathOf(module: IrModule, input: InputSpec = InputSpec.EMPTY): PathResult =
    SbpfMachine(module, recordTrace = true, input = input).use { it.results() }.single()

fun PathResult.pcs() = trace.map { it.last() }
