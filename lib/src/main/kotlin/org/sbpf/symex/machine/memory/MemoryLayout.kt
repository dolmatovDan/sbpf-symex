package org.sbpf.symex.machine.memory

import io.ksmt.utils.asExpr
import org.sbpf.symex.ir.RoRegion
import org.sbpf.symex.machine.SbpfContext
import org.sbpf.symex.machine.SbpfSizeSort
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UExpr

// VM address space (solana-sbpf, ebpf.rs): the high 32 bits of an address select a slot, the low 32 bits are the
// offset inside it. The runner is agave 4.3 with all features enabled (sbpf-ir/docs/runner.md): no gaps between stack
// frames, so the stack is one contiguous region in v0 and v3 alike.
const val MM_RODATA_V3_START = 0x000000000uL
const val MM_RODATA_V0_START = 0x100000000uL
const val MM_STACK_START = 0x200000000uL
const val MM_HEAP_START = 0x300000000uL
const val MM_INPUT_START = 0x400000000uL

const val STACK_SIZE = 0x40000uL
const val DEFAULT_HEAP_SIZE = 0x8000uL

// Offsets inside a slot are limited to 28 bits so that the key fits into a non-negative Int (see key).
private const val OFFSET_BITS = 28
private const val MAX_SLOT = 4uL
private const val MAX_OFFSET = 0xFFFFFFFuL

// The VM region an address belongs to, coarsely: what shape analysis reasons about.
enum class VmRegion { Rodata, Stack, Heap, Input }

// What a memory region holds. The input region is cut the way the runner maps it (memory-notes.md, 3.2): the shared
// buffer (entry count, account headers, rent_epoch, instruction data, program id, account pointers) and the data of
// every full account as a region of its own; the realloc spare after the data has no region at all.
sealed interface RegionKind {
    val vmRegion: VmRegion

    data object Rodata : RegionKind {
        override val vmRegion get() = VmRegion.Rodata
    }

    data object Stack : RegionKind {
        override val vmRegion get() = VmRegion.Stack
    }

    data object Heap : RegionKind {
        override val vmRegion get() = VmRegion.Heap
    }

    data object InputBuffer : RegionKind {
        override val vmRegion get() = VmRegion.Input
    }

    // Data of the full account at input entry `entry`.
    data class AccountData(val entry: Int) : RegionKind {
        override val vmRegion get() = VmRegion.Input
    }
}

// One VM memory region: [start, start + size). Immutable regions reject stores.
class MemoryRegion(val kind: RegionKind, val start: ULong, val size: ULong, val writable: Boolean) {
    val name: String get() = kind.toString()

    init {
        require(start shr 32 <= MAX_SLOT) { "$name: start 0x${start.toString(16)} is outside the VM slots" }
        // Both checks are needed: with the start offset past MAX_OFFSET the subtraction below would wrap around.
        require((start and 0xFFFFFFFFuL) <= MAX_OFFSET) { "$name: start 0x${start.toString(16)} has no key" }
        // A region never crosses a slot: start and the last byte share the slot.
        require(size <= MAX_OFFSET + 1uL - (start and 0xFFFFFFFFuL)) {
            "$name: size 0x${size.toString(16)} does not fit into the slot at 0x${start.toString(16)}"
        }
    }

    // Exclusive end; never overflows thanks to the slot check above.
    val end: ULong get() = start + size

    // Whether the access [addr, addr + n) lies inside the region. Written as addr <= end - n rather than addr + n <= end:
    // an addr near 2^64 would wrap around and pass.
    fun contains(addr: ULong, n: Int): Boolean =
        n.toULong() <= size && addr >= start && addr <= end - n.toULong()

    // The same as a formula over a symbolic address; n must fit the region (callers filter on n <= size).
    fun contains(ctx: SbpfContext, addr: UExpr<UBvSort>, n: Int): UBoolExpr = with(ctx) {
        require(n.toULong() <= size) { "$name: access of $n bytes does not fit" }
        mkAnd(
            mkBvUnsignedGreaterOrEqualExpr(addr, mkBv(start.toLong(), 64u)),
            mkBvUnsignedLessOrEqualExpr(addr, mkBv((end - n.toULong()).toLong(), 64u)),
        )
    }
}

// Regions of one program run: rodata as the loader maps it (ro_region of the IR), the stack, the heap and the input.
// The heap size and the sBPF version are parameters: the VM takes them from the transaction and the ELF.
class MemoryLayout(
    sbpfVersion: Int,
    roRegion: RoRegion,
    val input: InputSpec,
    heapSize: ULong = DEFAULT_HEAP_SIZE,
) {
    val rodata: MemoryRegion
    val stack = MemoryRegion(RegionKind.Stack, MM_STACK_START, STACK_SIZE, writable = true)
    val heap = MemoryRegion(RegionKind.Heap, MM_HEAP_START, heapSize, writable = true)

    init {
        // v0: code and rodata in slot 1; v3: only rodata, in slot 0 (memory-notes.md, 1.4). The loader (agave's
        // optimize_rodata = false, which the lifter copies) always starts the region at the slot start: in v0 the
        // bytes below the first section are zeros. A different start means the lifter's loader config changed.
        val expectedStart = if (sbpfVersion == 0) MM_RODATA_V0_START else MM_RODATA_V3_START
        require(roRegion.vaddr == expectedStart) {
            "ro_region at 0x${roRegion.vaddr.toString(16)} in sBPF v$sbpfVersion, " +
                "expected 0x${expectedStart.toString(16)}"
        }
        rodata = MemoryRegion(RegionKind.Rodata, roRegion.vaddr, roRegion.data.size.toULong(), writable = false)
    }

    // The input region in pieces (memory-notes.md, 3.2): the shared buffer up to the data of each full account, the
    // data itself (writable only if the program may change it), nothing for the realloc spare, the buffer again from
    // the end of the spare. The data of an account without data is an empty piece and is left out.
    val inputRegions: List<MemoryRegion> = buildList {
        val layout = input.layout
        var bufferStart = 0
        layout.entries.forEachIndexed { index, entry ->
            if (entry !is InputLayout.AccountEntry) return@forEachIndexed
            add(inputPiece(RegionKind.InputBuffer, bufferStart, entry.data, writable = true))
            val account = (input.entries[index] as InputEntry.Account).spec
            add(inputPiece(RegionKind.AccountData(index), entry.data, entry.spare, input.canChangeData(account)))
            bufferStart = entry.spaceEnd
        }
        add(inputPiece(RegionKind.InputBuffer, bufferStart, layout.size, writable = true))
    }.filter { it.size > 0uL }

    val regions: List<MemoryRegion> = listOf(rodata, stack, heap) + inputRegions

    // The region holding the whole access [addr, addr + n), or null: an AccessViolation. A store needs a writable
    // region. Regions do not overlap, so the first match is the only one. filter narrows the regions considered.
    fun findRegion(
        addr: ULong,
        n: Int,
        store: Boolean,
        filter: (MemoryRegion) -> Boolean = { true },
    ): MemoryRegion? = regions.firstOrNull { filter(it) && it.contains(addr, n) && (it.writable || !store) }

    // The full account entry whose address space [data, data + data_len + 10240) holds the whole access
    // [addr, addr + n), or null. The runtime names an access violation there after the account (vm.rs:393-440).
    fun accountDataRange(addr: ULong, n: Int = 1): Int? {
        if (addr < MM_INPUT_START) return null
        val offset = addr - MM_INPUT_START
        return input.layout.entries.indexOfFirst {
            it is InputLayout.AccountEntry && offset >= it.data.toULong() &&
                offset + n.toULong() <= it.spaceEnd.toULong()
        }.takeIf { it >= 0 }
    }

    // The name the runtime gives to an access violation of n bytes at addr (memory-notes.md, 3.3): inside an
    // account's address space it depends on what the program may do with the data, elsewhere it is
    // ProgramFailedToComplete. A store the program may make there either succeeds or grows the data (isGrowth), so it
    // never reaches here.
    fun accessViolationName(addr: ULong, n: Int, store: Boolean): String {
        val entry = accountDataRange(addr, n) ?: return PROGRAM_FAILED
        return checkNotNull(violationNameIn(entry, store)) {
            "a store at 0x${addr.toString(16)} into data the program may change"
        }
    }

    // The name of a violation inside the address space of the full account at `entry`, or null for a store into data
    // the program may change: such a store succeeds or grows the data, it is never a violation.
    fun violationNameIn(entry: Int, store: Boolean): String? {
        val account = (input.entries[entry] as InputEntry.Account).spec
        val canChange = input.canChangeData(account)
        return when {
            store && !account.isWritable -> "ReadonlyDataModified"
            store -> if (canChange) null else "ExternalAccountDataModified"
            canChange -> "InvalidRealloc"
            else -> "AccountDataTooSmall"
        }
    }

    // Data of the accounts the program may change, as [start, end), with the end of their address space (data, then
    // the realloc spare).
    private val changeableData: List<Triple<ULong, ULong, ULong>> = input.layout.entries.mapIndexedNotNull { i, laid ->
        val account = (input.entries[i] as? InputEntry.Account)?.spec ?: return@mapIndexedNotNull null
        if (laid !is InputLayout.AccountEntry || !input.canChangeData(account)) return@mapIndexedNotNull null
        val at = { offset: Int -> MM_INPUT_START + offset.toULong() }
        Triple(at(laid.data), at(laid.spare), at(laid.spaceEnd))
    }

    // A store of n bytes at addr the runtime would let grow the data of an account (the access violation handler,
    // transaction.rs:518-622): inside the address space of an account whose data the program may change, but not
    // entirely inside its current data. The machine does not model the growth.
    fun isGrowth(addr: ULong, n: Int): Boolean = changeableData.any { (start, end, spaceEnd) ->
        addr >= start && addr <= spaceEnd - n.toULong() && addr > end - n.toULong()
    }

    // The same as a formula over a symbolic address.
    fun growthCondition(ctx: SbpfContext, addr: UExpr<UBvSort>, n: Int): UBoolExpr = with(ctx) {
        val cases = changeableData.map { (start, end, spaceEnd) ->
            mkAnd(
                mkBvUnsignedGreaterOrEqualExpr(addr, mkBv(start.toLong(), 64u)),
                mkBvUnsignedLessOrEqualExpr(addr, mkBv((spaceEnd - n.toULong()).toLong(), 64u)),
                mkBvUnsignedGreaterExpr(addr, mkBv((end - n.toULong()).toLong(), 64u)),
            )
        }
        if (cases.isEmpty()) falseExpr else mkOr(cases)
    }

    // What the byte at addr is in the input region (an account field, instruction data…), or null outside it.
    fun fieldAt(addr: ULong): InputField? {
        if (addr < MM_INPUT_START || addr - MM_INPUT_START >= input.layout.size.toULong()) return null
        return input.layout.fieldAt((addr - MM_INPUT_START).toInt())
    }

    private fun inputPiece(kind: RegionKind, from: Int, to: Int, writable: Boolean) =
        MemoryRegion(kind, MM_INPUT_START + from.toULong(), (to - from).toULong(), writable)
}

// Key of a byte in the memory collection: the slot in bits 28..31 and the offset in bits 0..27. Collection keys are
// 32-bit (usvm's size sort) and compared as signed, so the key must stay non-negative: 28 offset bits leave room for
// slots 0..4 below 2^31. The mapping is injective only on addresses inside the slots' first 2^28 bytes, which is
// why every access is bounds-checked before it reaches the collection.
fun key(addr: ULong): Int {
    val slot = addr shr 32
    val offset = addr and 0xFFFFFFFFuL
    require(slot <= MAX_SLOT && offset <= MAX_OFFSET) { "address 0x${addr.toString(16)} has no key" }
    return (slot.toInt() shl OFFSET_BITS) or offset.toInt()
}

// Per violation name: the access [addr, addr + n) lies entirely in the address space [data, data + data_len + 10240)
// of an account where the runtime gives a violation that name (accessViolationName). The spaces do not overlap.
// Grouped by the name the runtime gives to a violation there (violationNameIn): one condition per name, at most two
// per access kind, so that splitting a violation by name costs a few solver checks however many accounts there are.
fun MemoryLayout.accountSpaceConditions(
    ctx: SbpfContext,
    addr: UExpr<UBvSort>,
    n: Int,
    store: Boolean,
): Map<String, UBoolExpr> = with(ctx) {
    input.layout.entries.withIndex()
        .mapNotNull { (index, laid) -> (laid as? InputLayout.AccountEntry)?.let { index to it } }
        .filter { (_, laid) -> laid.spaceEnd - laid.data >= n }
        .mapNotNull { (index, laid) ->
            val name = violationNameIn(index, store) ?: return@mapNotNull null
            name to mkAnd(
                mkBvUnsignedGreaterOrEqualExpr(addr, mkBv((MM_INPUT_START + laid.data.toULong()).toLong(), 64u)),
                mkBvUnsignedLessOrEqualExpr(addr, mkBv((MM_INPUT_START + (laid.spaceEnd - n).toULong()).toLong(), 64u)),
            )
        }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, spaces) -> mkOr(spaces) }
}

private const val PROGRAM_FAILED = "ProgramFailedToComplete"

// The same mapping for a symbolic address: bits 32..35 (the slot) over bits 0..27 (the offset). It agrees with key
// exactly on the addresses accessCondition allows: there the dropped bits 28..31 and 36..63 are zero.
fun SbpfContext.symbolicKey(addr: UExpr<UBvSort>): UExpr<SbpfSizeSort> =
    mkBvConcatExpr(mkBvExtractExpr(35, 32, addr), mkBvExtractExpr(27, 0, addr)).asExpr(bv32Sort)

// findRegion as a formula: the access [addr, addr + n) lies in some region (a writable one for a store) that passes
// filter. Bounds are compared as addr <= end - n, like MemoryRegion.contains, so addr + n cannot wrap around.
fun MemoryLayout.accessCondition(
    ctx: SbpfContext,
    addr: UExpr<UBvSort>,
    n: Int,
    store: Boolean,
    filter: (MemoryRegion) -> Boolean = { true },
): UBoolExpr =
    with(ctx) {
        val cases = regions
            .filter { filter(it) && n.toULong() <= it.size && (it.writable || !store) }
            .map { it.contains(ctx, addr, n) }
        if (cases.isEmpty()) falseExpr else mkOr(cases)
    }
