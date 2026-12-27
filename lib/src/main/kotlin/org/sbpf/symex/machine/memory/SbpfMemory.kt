package org.sbpf.symex.machine.memory

import io.ksmt.expr.KBvExtractExpr
import io.ksmt.sort.KBv8Sort
import io.ksmt.utils.asExpr
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.SbpfContext
import org.sbpf.symex.machine.SbpfSizeSort
import org.sbpf.symex.machine.SbpfState
import org.sbpf.symex.machine.SbpfType
import org.sbpf.symex.machine.bits
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.api.fillRange
import org.usvm.collection.array.UAllocatedArrayReading
import org.usvm.collection.array.UArrayIndexLValue
import org.usvm.collection.array.UArrayRegion
import org.usvm.collection.array.UArrayRegionId
import org.usvm.collection.field.UFieldLValue
import java.math.BigInteger

// Memory of one path (memory-notes.md, 7). All writable VM regions live in one byte array `mem`, an allocated usvm
// array: an untouched byte reads as 0, which is what the stack and the heap need. The instruction data and the data
// of every account are copied into it from `input0`, an input array whose untouched bytes are fresh symbols; the
// account fields is_signer, key and lamports are input symbols of their own (fields of a static object per account),
// written into `mem` byte by byte; the rest of the input region (the layout) is written as constants. rodata is never
// written, so it stays in its own array `ro`: a symbolic load takes it from there, a constant one reads the ByteArray
// directly. The array index is the 32-bit key of MemoryLayout, so a constant address resolves through the update log
// without the solver.
class SbpfMemoryModel(
    val layout: MemoryLayout,
    // rodata is immutable: a load from a constant address takes the byte from here, not from an array.
    val rodata: ByteArray,
    val mem: UConcreteHeapRef,
    // The initial bytes of the input region, indexed by the offset inside the region.
    val input0: UConcreteHeapRef,
    // rodata as an array, indexed by the offset inside the region: for loads by a symbolic address.
    val ro: UConcreteHeapRef,
    // Per input entry: the static object whose fields are the account's input symbols; null for a duplicate.
    val accounts: List<UConcreteHeapRef?>,
)

// Account fields read as input symbols, with their width in bits.
enum class AccountField(val bits: Int) {
    IsSigner(8),
    Key(256),
    Lamports(64),
}

typealias ByteExpr = UExpr<KBv8Sort>

private typealias ByteRegion = UArrayRegion<SbpfType, KBv8Sort, SbpfSizeSort>

val SbpfState.memoryModel: SbpfMemoryModel
    get() = requireNotNull(memoryModelOrNull) { "memory is not initialized" }

// Sets up the memory of the initial state: allocates the arrays, copies the instruction data and the account data
// from input0 into the input region (one ranged update per byte string), writes the account field symbols, fills ro
// with rodata, writes the non-zero layout bytes (mem is zero already) and constrains the inputs: known values of
// concrete bytes and fields, is_signer is 0 or 1, keys of distinct accounts differ.
// Static references are what make usvm read input0 and the account fields as inputs (mapWithStaticAsSymbolic).
fun SbpfState.initializeMemory(module: IrModule, input: InputSpec, heapSize: ULong) = with(ctx) {
    val inputLayout = input.layout
    val layout = MemoryLayout(module.sbpfVersion, module.roRegion, input, heapSize)
    val mem = memory.allocConcrete(SbpfType)
    val input0 = memory.allocStatic(SbpfType)
    val ro = memory.allocConcrete(SbpfType)
    val accounts = input.entries.map { if (it is InputEntry.Account) memory.allocStatic(SbpfType) else null }
    memoryModelOrNull = SbpfMemoryModel(layout, module.roRegion.data, mem, input0, ro, accounts)

    val inputKey = key(MM_INPUT_START)
    for (range in inputLayout.inputRanges) {
        if (range.isEmpty()) continue
        updateByteRegion { region ->
            copyInto(region, input0, mkBv(range.first), mkBv(inputKey + range.first), range.count(), trueExpr)
        }
    }
    constrainBytes(input.ix, inputLayout.ixOffset)
    val keys = mutableListOf<UExpr<UBvSort>>()
    for (laid in inputLayout.accounts) {
        val account = laid.account
        val isSigner = writeField(laid.entry, AccountField.IsSigner, laid.flags + 1)
        val key = writeField(laid.entry, AccountField.Key, laid.key)
        val lamports = writeField(laid.entry, AccountField.Lamports, laid.lamports)
        // The serializer writes the flag as 0 or 1: other byte values would give paths no run can take.
        pathConstraints += mkBvUnsignedLessOrEqualExpr(isSigner, mkBv(1, bv8Sort))
        (account.isSigner as? Field.Concrete)?.let {
            pathConstraints += mkEq(isSigner, mkBv(if (it.value) 1 else 0, bv8Sort))
        }
        (account.key as? Field.Concrete)?.let { pathConstraints += mkEq(key, pubkeyValue(it.value)) }
        (account.lamports as? Field.Concrete)?.let {
            pathConstraints += mkEq(lamports, mkBv(it.value.toLong(), bv64Sort))
        }
        constrainBytes(account.data, laid.data)
        // Equal keys would make the entries one account, a duplicate: another layout.
        keys.forEach { other -> pathConstraints += mkNot(mkEq(other, key)) }
        keys += key
    }
    // One update node per byte (usvm's initializedArray), built once and shared by every path.
    if (module.roRegion.data.isNotEmpty()) {
        val content = module.roRegion.data.map { mkBv(it) as ByteExpr }
        updateByteRegion { region ->
            region.initializeAllocatedArray(
                address = ro.address,
                arrayType = SbpfType,
                sort = bv8Sort,
                content = content,
                operationGuard = trueExpr,
                ownership = memory.ownership,
            )
        }
    }
    val layoutBytes = inputLayout.layoutBytes()
    for (offset in layoutBytes.indices) {
        if (layoutBytes[offset] == 0.toByte() || !inputLayout.isKnown(offset)) continue
        memory.write(memLValue(mkBv(inputKey + offset)), mkBv(layoutBytes[offset]), trueExpr)
    }
}

// The input symbol of a field of the account at input entry `entry` (a full one).
fun SbpfState.accountField(entry: Int, field: AccountField): UExpr<UBvSort> {
    val ref = requireNotNull(memoryModel.accounts[entry]) { "entry $entry is a duplicate" }
    return memory.read(UFieldLValue(ctx.mkBvSort(field.bits.toUInt()), ref, field))
}

// The byte at offset in the input region as it is now (in mem).
fun SbpfState.inputByte(offset: Int): ByteExpr = memByte(ctx.mkBv(key(MM_INPUT_START) + offset))

// `size` bytes at offset in the input region as they are now, as one little-endian value.
fun SbpfState.inputValue(offset: Int, size: Int): UExpr<UBvSort> = concatBytes(List(size) { inputByte(offset + it) })

// The byte at offset in the input region before the run, for the byte strings that come from input0 (instruction
// data, account data): input0 is never written.
fun SbpfState.initialInputByte(offset: Int): ByteExpr = memory.read(inputLValue(offset))

// A public key (a key or an owner) as the 256-bit value the key field holds: the byte at the lowest address is the
// least significant.
fun SbpfContext.pubkeyValue(bytes: ByteArray): UExpr<UBvSort> =
    mkBv(BigInteger(1, bytes.reversedArray()), mkBvSort(AccountField.Key.bits.toUInt()))

// Writes the field symbol into the input region at offset, byte by byte (little-endian), and returns it.
private fun SbpfState.writeField(entry: Int, field: AccountField, offset: Int): UExpr<UBvSort> {
    val value = accountField(entry, field)
    for (k in 0 until field.bits / 8) {
        memory.write(memLValue(ctx.mkBv(key(MM_INPUT_START) + offset + k)), byteOf(value, k), ctx.trueExpr)
    }
    return value
}

// Concrete bytes of a byte string that starts at offset in the input constrain input0 there.
private fun SbpfState.constrainBytes(bytes: BytesMode, offset: Int) {
    if (bytes !is BytesMode.Concrete) return
    bytes.bytes.forEachIndexed { i, byte ->
        pathConstraints += ctx.mkEq(memory.read(inputLValue(offset + i)), ctx.mkBv(byte))
    }
}

// The value of [addr, addr + w/8) as a 64-bit term (zero-extended, little-endian), or null: the access is an
// AccessViolation. The address is a constant, so the region and the keys are computed without the solver.
fun SbpfState.loadConst(addr: ULong, width: Width): UExpr<UBvSort>? {
    val model = memoryModel
    val n = width.bits / 8
    val region = model.layout.findRegion(addr, n, store = false) ?: return null
    val bytes = List(n) { k -> readByte(region, addr + k.toULong()) }
    return ctx.zextTo(Width.W64, concatBytes(bytes))
}

// The caller has checked the entire range against this region.
internal fun SbpfState.readByte(region: MemoryRegion, addr: ULong): ByteExpr =
    if (region === memoryModel.layout.rodata) {
        ctx.mkBv(memoryModel.rodata[(addr - region.start).toInt()])
    } else {
        memByte(ctx.mkBv(key(addr)))
    }

// Writes value (its width is the store width) to [addr, addr + w/8); false means an AccessViolation, and then
// nothing is written: the VM checks the whole access before touching memory.
fun SbpfState.storeConst(addr: ULong, value: UExpr<UBvSort>): Boolean {
    val n = value.bits / 8
    memoryModel.layout.findRegion(addr, n, store = true) ?: return false
    for (k in 0 until n) {
        memory.write(memLValue(ctx.mkBv(key(addr + k.toULong()))), byteOf(value, k), ctx.trueExpr)
    }
    return true
}

// The same for a symbolic address, on a path where accessCondition already holds: the keys are valid, and the
// region is unknown, so a byte is ro[offset] when the address falls into rodata and mem[key] otherwise.
fun SbpfState.loadSymbolic(addr: UExpr<UBvSort>, width: Width): UExpr<UBvSort> {
    val rodata = memoryModel.layout.rodata
    val bytes = List(width.bits / 8) { k ->
        val a = byteAddr(addr, k)
        val fromMem = memByte(ctx.symbolicKey(a))
        if (rodata.size == 0uL) {
            fromMem
        } else {
            val offset = ctx.mkBvSubExpr(a, ctx.mkBv(rodata.start.toLong(), 64u))
            val fromRo = memory.read(roLValue(ctx.mkBvExtractExpr(31, 0, offset).asExpr(ctx.bv32Sort)))
            ctx.mkIte(rodata.contains(ctx, a, 1), fromRo, fromMem)
        }
    }
    return ctx.zextTo(Width.W64, concatBytes(bytes))
}

fun SbpfState.storeSymbolic(addr: UExpr<UBvSort>, value: UExpr<UBvSort>) {
    for (k in 0 until value.bits / 8) {
        memory.write(memLValue(ctx.symbolicKey(byteAddr(addr, k))), byteOf(value, k), ctx.trueExpr)
    }
}

// The complete writable range fits in one slot, so the inclusive end cannot wrap.
internal fun SbpfState.fillBytes(dst: UExpr<UBvSort>, value: UExpr<UBvSort>, size: Int) = with(ctx) {
    memory.fillRange(memoryModel.mem, SbpfType, bv8Sort, symbolicKey(dst), mkBv(size), byteOf(value, 0), trueExpr)
}

// The caller checked the complete source and destination ranges. Capture mem before any writes.
// For a symbolic source only one of the two guards can hold. The ro array is immutable.
internal fun SbpfState.copyBytes(dst: UExpr<UBvSort>, src: UExpr<UBvSort>, size: Int) = with(ctx) {
    val rodata = memoryModel.layout.rodata
    val isRo = if (size.toULong() <= rodata.size) rodata.contains(ctx, src, size) else falseExpr
    val dstKey = symbolicKey(dst)
    updateByteRegion { region ->
        val fromMem = if (isRo == trueExpr) {
            region
        } else {
            copyInto(region, memoryModel.mem, symbolicKey(src), dstKey, size, mkNot(isRo))
        }
        if (isRo == falseExpr) {
            fromMem
        } else {
            val offset = mkBvSubExpr(src, mkBv(rodata.start.toLong(), 64u))
            copyInto(fromMem, memoryModel.ro, mkBvExtractExpr(31, 0, offset).asExpr(bv32Sort), dstKey, size, isRo)
        }
    }
}

// mem[dstKey, dstKey + size) := source[srcIdx, srcIdx + size), one ranged update. The last destination index is
// inclusive (USymbolicArrayCopyAdapter.includesSymbolically).
private fun SbpfState.copyInto(
    region: ByteRegion,
    source: UConcreteHeapRef,
    srcIdx: UExpr<SbpfSizeSort>,
    dstKey: UExpr<SbpfSizeSort>,
    size: Int,
    guard: UBoolExpr,
): ByteRegion = region.memcpy(
    srcRef = source,
    dstRef = memoryModel.mem,
    type = SbpfType,
    elementSort = ctx.bv8Sort,
    fromSrcIdx = srcIdx,
    fromDstIdx = dstKey,
    toDstIdx = ctx.mkBvAddExpr(dstKey, ctx.mkBv(size - 1)),
    operationGuard = guard,
    ownership = memory.ownership,
)

// Replaces the byte array region (all arrays of SbpfType × bv8 live in it) with update applied.
private fun SbpfState.updateByteRegion(update: SbpfState.(ByteRegion) -> ByteRegion) {
    val regionId = UArrayRegionId<SbpfType, KBv8Sort, SbpfSizeSort>(SbpfType, ctx.bv8Sort)
    val region = memory.getRegion(regionId)
    check(region is UArrayRegion<SbpfType, KBv8Sort, SbpfSizeSort>) { "byte memory is not an array region: $region" }
    memory.setRegion(regionId, update(region))
}

private fun SbpfState.byteAddr(addr: UExpr<UBvSort>, k: Int): UExpr<UBvSort> =
    if (k == 0) addr else ctx.mkBvAddExpr(addr, ctx.mkBv(k.toLong(), 64u))

// Byte k of a value: bits 8k+7..8k.
private fun SbpfState.byteOf(value: UExpr<UBvSort>, k: Int): ByteExpr =
    ctx.mkBvExtractExpr(8 * k + 7, 8 * k, value).asExpr(ctx.bv8Sort)

// Little-endian: the byte at the lowest address is the least significant.
private fun SbpfState.concatBytes(bytes: List<ByteExpr>): UExpr<UBvSort> = mergedExtract(bytes)
    ?: bytes.drop(1).fold(bytes.first().asExpr(ctx.mkBvSort(8u))) { acc, byte -> ctx.mkBvConcatExpr(byte, acc) }

// Bytes stored by storeConst are extract(8k+7, 8k, v) terms; read back, adjacent ones fold into one extract of v
// (the whole v when it is read entirely). KSMT does this only in its full rewriter, not when a term is built, so
// without this a 64-bit store and load would turn r1 into concat(extract(63, 56, r1), …).
private fun SbpfState.mergedExtract(bytes: List<ByteExpr>): UExpr<UBvSort>? {
    val first = bytes.first() as? KBvExtractExpr ?: return null
    val source = first.value
    val low = first.low
    bytes.forEachIndexed { k, byte ->
        if (byte !is KBvExtractExpr || byte.value != source || byte.low != low + 8 * k || byte.high != byte.low + 7) {
            return null
        }
    }
    val high = low + 8 * bytes.size - 1
    return if (low == 0 && high == source.bits - 1) source else ctx.mkBvExtractExpr(high, low, source)
}

// USVM can defer a read from an empty copy source until composition with caller memory.
// Our private mem starts at zero and has no caller. Keep copied zero bytes concrete.
private fun SbpfState.memByte(index: UExpr<SbpfSizeSort>): ByteExpr {
    val value = memory.read(memLValue(index))
    if (value is UAllocatedArrayReading<*, *, *> &&
        value.collection.collectionId.address == memoryModel.mem.address &&
        value.collection.updates.isEmpty()
    ) {
        return ctx.mkBv(0.toByte())
    }
    return value
}

private fun SbpfState.memLValue(key: UExpr<SbpfSizeSort>) =
    UArrayIndexLValue(ctx.bv8Sort, memoryModel.mem, key, SbpfType)

private fun SbpfState.inputLValue(offset: Int) =
    UArrayIndexLValue(ctx.bv8Sort, memoryModel.input0, ctx.mkBv(offset), SbpfType)

private fun SbpfState.roLValue(offset: UExpr<SbpfSizeSort>) =
    UArrayIndexLValue(ctx.bv8Sort, memoryModel.ro, offset, SbpfType)
