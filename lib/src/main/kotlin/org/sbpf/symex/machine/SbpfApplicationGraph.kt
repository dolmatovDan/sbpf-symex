package org.sbpf.symex.machine

import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.Fault
import org.sbpf.symex.ir.IrBlock
import org.sbpf.symex.ir.IrFunction
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.Step
import org.sbpf.symex.ir.Stmt
import org.usvm.statistics.ApplicationGraph

// A step is a statement or a block exit. A statement's successor is the next step of its block; an exit's successors
// are the first steps of the blocks it leads to. Steps are plain classes, so keys are by identity.
class SbpfApplicationGraph(module: IrModule) : ApplicationGraph<IrFunction, Step> {
    private val blocks = module.functions.flatMap { it.blocks }.associateBy { it.start }
    private val functions = module.functions.associateBy { it.entry }

    private val stepFunction = HashMap<Step, IrFunction>()
    private val successors = HashMap<Step, List<Step>>()
    private val callees = HashMap<Step, IrFunction>()

    init {
        for (function in module.functions) {
            for (block in function.blocks) {
                val steps = steps(block)
                for ((step, next) in steps.zipWithNext()) successors[step] = listOf(next)
                successors[block.exit] = block.exit.targets().map { blockEntry(it) }
                for (step in steps) stepFunction[step] = function
                (block.exit as? Exit.Call)?.let { callees[it] = function(it.target) }
            }
        }
    }

    internal val textVaddr = module.textVaddr

    // A call at the end of .text can still fail in the callee. Overrun happens only if it returns.
    private val overruns = HashMap<Step, Exit.Trap>()

    internal fun returnSite(call: Step): Step = successors.getValue(call).singleOrNull() ?: overruns.getOrPut(call) {
        syntheticTrap(call, Fault.ExecutionOverrun)
    }

    private fun syntheticTrap(after: Step, fault: Fault): Exit.Trap {
        val trap = Exit.Trap(checkNotNull(after.pc) + 1, fault)
        stepFunction[trap] = methodOf(after)
        successors[trap] = emptyList()
        return trap
    }

    // A callx may land in the middle of a block. Keep the check preceding its instruction at the same pc.
    private val instructions by lazy {
        buildMap {
            for (block in blocks.values) {
                for (step in steps(block)) {
                    val pc = step.pc ?: continue
                    putIfAbsent(pc, step)
                    // In verified text a constant assignment spanning two slots is lddw. Its second slot has
                    // opcode zero: a callx there traces that slot, then fails with UnsupportedInstruction.
                    if (step is Stmt.Assign && step.value is Expr.Const) {
                        val next = successors.getValue(step).single()
                        val after = next.pc ?: (next as Exit.Next).target
                        if (after == pc + 2) {
                            put(pc + 1, syntheticTrap(step, Fault.UnsupportedInstruction))
                        }
                    }
                }
            }
        }
    }

    // lift.rs adds a trap at the end if the last instruction can fall through (including a final two-slot lddw).
    internal val textSlots by lazy {
        val last = instructions.keys.max()
        val exit = instructions.getValue(last)
        if (exit is Exit.Trap && exit.error == Fault.ExecutionOverrun) last else last + 1
    }

    internal fun instructionAt(pc: Int): Step? = instructions[pc]

    private val predecessors = successors.entries
        .flatMap { (step, next) -> next.map { it to step } }
        .groupBy({ it.first }, { it.second })

    private val callers = callees.entries.groupBy({ it.value }, { it.key })

    override fun predecessors(node: Step) = predecessors[node].orEmpty().asSequence()

    override fun successors(node: Step) = successors.getValue(node).asSequence()

    override fun callees(node: Step) = listOfNotNull(callees[node]).asSequence()

    override fun callers(method: IrFunction) = callers[method].orEmpty().asSequence()

    // A function's first block starts at entry.
    override fun entryPoints(method: IrFunction) = sequenceOf(blockEntry(method.entry))

    override fun exitPoints(method: IrFunction) =
        method.blocks.asSequence().map { it.exit }.filter { it is Exit.Return || it is Exit.Trap }

    override fun methodOf(node: Step) = stepFunction.getValue(node)

    override fun statementsOf(method: IrFunction) = method.blocks.asSequence().flatMap { steps(it) }

    // The first step of the block starting at start: where an exit leads. For an empty block it is the exit itself.
    fun blockEntry(start: Int): Step = block(start).let { it.statements.firstOrNull() ?: it.exit }

    private fun steps(block: IrBlock): List<Step> = block.statements + block.exit

    private fun block(start: Int) = requireNotNull(blocks[start]) { "no block at pc $start" }

    private fun function(entry: Int) = requireNotNull(functions[entry]) { "no function at pc $entry" }
}

// Block starts within the same control flow, shared by the graph and the loop search. For calls this is the
// return site. Direct targets are in callees, indirect targets are resolved at runtime via instructionAt.
fun Exit.targets(): List<Int> = when (this) {
    is Exit.Next -> listOf(target)
    is Exit.Branch -> listOf(thenTarget, elseTarget)
    is Exit.Call -> listOfNotNull(next)
    is Exit.Callx -> listOfNotNull(next)
    is Exit.Syscall -> listOfNotNull(next)
    is Exit.Return, is Exit.Trap -> emptyList()
}
