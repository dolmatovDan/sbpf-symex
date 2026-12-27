package org.sbpf.symex.machine

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.Fault
import org.sbpf.symex.ir.IrBlock
import org.sbpf.symex.ir.IrFunction
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.RoRegion
import org.sbpf.symex.ir.Stmt
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.MM_RODATA_V0_START
import org.sbpf.symex.machine.memory.MM_RODATA_V3_START

// IR for machine tests is built with the model's constructors, without JSON.

fun reg(index: Int) = Expr.Reg(index)

fun imm(value: ULong, width: Width = Width.W64) = Expr.Const(value, width)

fun bin(op: BinOp, a: Expr, b: Expr) = Expr.Bin(op, a, b)

fun assign(pc: Int, dst: Int, value: Expr) = Stmt.Assign(pc, dst, value)

fun check(pc: Int, cond: Expr, error: Fault = Fault.DivideByZero) = Stmt.Check(pc, cond, error)

fun load(pc: Int, dst: Int, width: Width, addr: Expr) = Stmt.Load(pc, dst, width, addr)

fun store(pc: Int, width: Width, addr: Expr, value: Expr) = Stmt.Store(pc, width, addr, value)

fun block(start: Int, vararg statements: Stmt, exit: Exit) =
    IrBlock(start, noreturn = false, statements = statements.toList(), exit = exit)

fun function(name: String, vararg blocks: IrBlock) = IrFunction(blocks.first().start, name, blocks.toList())

// Address reg + offset, as the lifter writes a memory operand.
fun at(base: Int, offset: Long) = bin(BinOp.Add, reg(base), imm(offset.toULong()))

// A program of one block ending in return: the shape of most machine tests.
fun program(vararg statements: Stmt, sbpfVersion: Int = 3, rodata: ByteArray = ByteArray(0)) = module(
    function("entrypoint", block(0, *statements, exit = Exit.Return(statements.size))),
    sbpfVersion = sbpfVersion,
    rodata = rodata,
)

// rodata starts at its slot for the version (memory-notes.md, 1.4): slot 1 in v0, slot 0 in v3, as the loader maps it.
fun module(
    vararg functions: IrFunction,
    entrypoint: Int = functions.first().entry,
    sbpfVersion: Int = 3,
    rodata: ByteArray = ByteArray(0),
    textVaddr: ULong = 0x100000000uL,
    addressTaken: List<Int> = emptyList(),
) = IrModule(
    formatVersion = 1,
    sbpfVersion = sbpfVersion,
    entrypoint = entrypoint,
    textVaddr = textVaddr,
    roRegion = RoRegion(if (sbpfVersion == 0) MM_RODATA_V0_START else MM_RODATA_V3_START, rodata),
    addressTaken = addressTaken,
    functions = functions.toList(),
)

// r1 = bound; r3 = 0; while (r3 < r1) r3++. The bound comes from the first statement.
fun countTo(bound: Stmt) = module(
    function(
        "entrypoint",
        block(0, bound, assign(1, 3, imm(0uL)), exit = Exit.Next(2)),
        block(2, exit = Exit.Branch(2, Expr.Cmp(CmpOp.Ult, reg(3), reg(1)), 3, 4)),
        block(3, assign(3, 3, bin(BinOp.Add, reg(3), imm(1uL))), exit = Exit.Next(2, pc = 4)),
        block(4, exit = Exit.Return(5)),
    ),
)

// The statements in one block ending with exit(pc after them); returns at 1000 and 1001 are the targets of
// branchOnZero.
fun branchingProgram(vararg statements: Stmt, exit: (Int) -> Exit = { Exit.Return(it) }) = module(
    function(
        "entrypoint",
        block(0, *statements, exit = exit(statements.size)),
        block(1000, exit = Exit.Return(1000)),
        block(1001, exit = Exit.Return(1001)),
    ),
)

// if (r == 0) to the return at 1000, else to the one at 1001: the register reaches the solver.
fun branchOnZero(register: Int): (Int) -> Exit =
    { pc -> Exit.Branch(pc, Expr.Cmp(CmpOp.Eq, reg(register), imm(0uL)), 1000, 1001) }

// ldxb r3, [r2]; n byte stores at distinct symbolic stack addresses r10 - 0x200 + r3 + i; ldxb r5, [r10 - 0x100 + r3];
// if (r5 == 0): the read of r5 reaches the solver carrying the n stores in its update log. Distinct addresses: usvm
// drops an earlier write to a key equal to the new one.
fun storesThenSymbolicLoad(n: Int): IrModule {
    val stackAt = { offset: Long -> bin(BinOp.Add, bin(BinOp.Add, reg(10), imm(offset.toULong())), reg(3)) }
    val stores = List(n) { store(1 + it, Width.W8, stackAt(-0x200L + it), imm((it % 256).toULong(), Width.W8)) }
    return branchingProgram(
        load(0, 3, Width.W8, reg(2)),
        *stores.toTypedArray(),
        load(1 + n, 5, Width.W8, stackAt(-0x100L)),
        exit = branchOnZero(5),
    )
}

// One completed step before an unsupported instruction, for the interpreter and metrics tests.
fun unsupportedSyscall() = module(
    function("entrypoint", block(0, assign(0, 1, imm(0uL)), exit = Exit.Syscall(1, 0u, null, null))),
)
