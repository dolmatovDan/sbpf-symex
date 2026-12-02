package org.sbpf.symex.machine.memory

import org.sbpf.symex.ir.RoRegion
import org.sbpf.symex.machine.PROGRAM_ID
import org.sbpf.symex.machine.SbpfComponents
import org.sbpf.symex.machine.SbpfContext
import org.usvm.UMachineOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MemoryLayoutTest {
    // 16 bytes of instruction data: a 64-byte input region without accounts.
    private val noAccounts = InputSpec(PROGRAM_ID, BytesMode.Symbolic(16))

    private fun account(data: Int, writable: Boolean, owned: Boolean) = InputEntry.Account(
        AccountSpec(
            key = Field.Symbolic,
            owner = if (owned) PROGRAM_ID else ByteArray(32),
            lamports = Field.Symbolic,
            data = BytesMode.Symbolic(data),
            isWritable = writable,
        ),
    )

    // One account of every kind: data the program may change, read-only data, a foreign account, a duplicate and an
    // account without data.
    private val withAccounts = InputSpec(
        PROGRAM_ID,
        BytesMode.Symbolic(4),
        listOf(
            account(data = 16, writable = true, owned = true),
            account(data = 8, writable = false, owned = true),
            account(data = 5, writable = true, owned = false),
            InputEntry.Duplicate(0),
            account(data = 0, writable = true, owned = true),
        ),
    )

    private fun layout(version: Int = 3, rodata: Int = 16, input: InputSpec = noAccounts) = MemoryLayout(
        version,
        RoRegion(if (version == 0) MM_RODATA_V0_START else MM_RODATA_V3_START, ByteArray(rodata)),
        input,
    )

    private fun InputSpec.entry(index: Int) = layout.entries[index] as InputLayout.AccountEntry

    // rodata lives in slot 1 in v0 (together with the code) and in slot 0 in v3; the other regions do not move.
    @Test
    fun rodataSlotByVersion() {
        assertEquals(MM_RODATA_V0_START, layout(version = 0).rodata.start)
        assertEquals(MM_RODATA_V3_START, layout(version = 3).rodata.start)
        val v3 = layout(version = 3)
        assertEquals(MM_STACK_START, v3.stack.start)
        assertEquals(MM_HEAP_START, v3.heap.start)
        assertEquals(MM_INPUT_START, v3.inputRegions.single().start)
        assertEquals(64uL, v3.inputRegions.single().size)
        assertEquals(DEFAULT_HEAP_SIZE, v3.heap.size)
        // The region must start at the slot start: anything else means the lifter's loader config changed
        // (with optimize_rodata = true the v0 region would start at the first section).
        assertFailsWith<IllegalArgumentException> {
            MemoryLayout(0, RoRegion(MM_RODATA_V3_START, ByteArray(1)), noAccounts)
        }
        assertFailsWith<IllegalArgumentException> {
            MemoryLayout(0, RoRegion(MM_RODATA_V0_START + 0x120uL, ByteArray(216)), noAccounts)
        }
    }

    // The last n bytes of a region are accessible; one byte further is not, whatever the width.
    @Test
    fun boundsAtRegionEnd() {
        val l = layout()
        val end = l.stack.end
        for (n in listOf(1, 2, 4, 8)) {
            assertSame(l.stack, l.findRegion(end - n.toULong(), n, store = false), "last $n bytes")
            assertNull(l.findRegion(end - n.toULong() + 1uL, n, store = false), "$n bytes crossing the end")
        }
        assertSame(l.stack, l.findRegion(l.stack.start, 8, store = true))
        assertNull(l.findRegion(l.stack.start - 1uL, 8, store = false), "one byte below the stack")
        assertNull(l.findRegion(end, 1, store = false), "first byte past the stack")
    }

    // addr + n would wrap around to a small number and pass a naive check.
    @Test
    fun addressNearTopOfAddressSpace() {
        val l = layout()
        assertNull(l.findRegion(ULong.MAX_VALUE, 1, store = false))
        assertNull(l.findRegion(ULong.MAX_VALUE - 3uL, 8, store = false))
    }

    // rodata is readable but not writable; the input buffer is both.
    @Test
    fun rodataIsReadOnly() {
        val l = layout(rodata = 16)
        assertSame(l.rodata, l.findRegion(l.rodata.start, 8, store = false))
        assertNull(l.findRegion(l.rodata.start, 8, store = true))
        val input = l.inputRegions.single()
        assertSame(input, l.findRegion(input.start, 8, store = true))
    }

    // An empty rodata (as in hand-built IR) makes address 0 an AccessViolation in v3, where the slot is otherwise
    // rodata.
    @Test
    fun emptyRodata() {
        val l = layout(rodata = 0)
        assertNull(l.findRegion(0uL, 1, store = false))
        assertEquals(0uL, l.rodata.size)
    }

    // The input is cut as the runner maps it: buffer, data, (spare), buffer… An account without data has no data
    // region; the duplicate lives in the buffer.
    @Test
    fun inputRegions() {
        val l = layout(input = withAccounts)
        val kinds = l.inputRegions.map { it.kind }
        val buffer = RegionKind.InputBuffer
        val data = { entry: Int -> RegionKind.AccountData(entry) }
        assertEquals(listOf(buffer, data(0), buffer, data(1), buffer, data(2), buffer, buffer), kinds)
        val first = withAccounts.entry(0)
        assertEquals(MM_INPUT_START + first.data.toULong(), l.inputRegions[1].start)
        assertEquals(16uL, l.inputRegions[1].size)
        assertEquals(MM_INPUT_START + (first.spare + 10240).toULong(), l.inputRegions[2].start)
        assertEquals(MM_INPUT_START + withAccounts.layout.size.toULong(), l.inputRegions.last().end)
    }

    // Data is writable only if the program may change it (is_writable and owned by the program); the header around it
    // is always writable, and so is the data of a duplicate's original, through the same addresses.
    @Test
    fun dataRights() {
        val l = layout(input = withAccounts)
        fun dataAddr(entry: Int) = MM_INPUT_START + withAccounts.entry(entry).data.toULong()
        assertSame(l.inputRegions[1], l.findRegion(dataAddr(0), 8, store = true), "writable and owned")
        assertNull(l.findRegion(dataAddr(1), 8, store = true), "not writable")
        assertSame(l.inputRegions[3], l.findRegion(dataAddr(1), 8, store = false))
        assertNull(l.findRegion(dataAddr(2), 1, store = true), "owned by another program")
        assertSame(l.inputRegions[5], l.findRegion(dataAddr(2), 1, store = false))
        val lamports = MM_INPUT_START + withAccounts.entry(1).lamports.toULong()
        assertEquals(RegionKind.InputBuffer, l.findRegion(lamports, 8, store = true)?.kind, "the header is writable")
    }

    // The realloc spare has no region: nothing is accessible there, for any account; the account's address range
    // covers it, so that the runtime's name for the error can be found.
    @Test
    fun spareIsUnmapped() {
        val l = layout(input = withAccounts)
        for (entry in listOf(0, 1, 2, 4)) {
            val laid = withAccounts.entry(entry)
            val spare = MM_INPUT_START + laid.spare.toULong()
            assertNull(l.findRegion(spare, 1, store = false), "spare of $entry")
            assertNull(l.findRegion(spare, 1, store = true), "spare of $entry")
            assertNull(l.findRegion(spare - 4uL, 8, store = false), "a load crossing into the spare of $entry")
            assertEquals(entry, l.accountDataRange(spare))
            assertEquals(entry, l.accountDataRange(spare + 10239uL))
            assertNull(l.accountDataRange(spare + 10240uL), "pad8 or rent_epoch after the spare")
            assertNull(l.accountDataRange(spare + 10236uL, 8), "an access crossing the end of the space")
            assertEquals(entry, l.accountDataRange(spare + 10232uL, 8))
        }
        assertNull(l.accountDataRange(MM_INPUT_START + withAccounts.entry(1).lamports.toULong()))
        assertNull(l.accountDataRange(MM_STACK_START))
    }

    @Test
    fun fieldAt() {
        val l = layout(input = withAccounts)
        val a = withAccounts.entry(2)
        fun at(offset: Int) = l.fieldAt(MM_INPUT_START + offset.toULong())
        assertEquals(InputField(null, InputFieldKind.Count), at(0))
        assertEquals(InputField(2, InputFieldKind.Flags), at(a.flags))
        assertEquals(InputField(2, InputFieldKind.Flags), at(a.key - 1))
        assertEquals(InputField(2, InputFieldKind.Key), at(a.key))
        assertEquals(InputField(2, InputFieldKind.Owner), at(a.owner + 31))
        assertEquals(InputField(2, InputFieldKind.Lamports), at(a.lamports))
        assertEquals(InputField(2, InputFieldKind.DataLen), at(a.dataLen + 7))
        assertEquals(InputField(2, InputFieldKind.Data), at(a.data + 4))
        assertEquals(InputField(2, InputFieldKind.Spare), at(a.spare))
        assertEquals(InputField(2, InputFieldKind.Padding), at(a.rentEpoch - 1), "pad8 of 5 bytes of data")
        assertEquals(InputField(2, InputFieldKind.RentEpoch), at(a.rentEpoch))
        assertEquals(InputField(3, InputFieldKind.Duplicate), at(withAccounts.layout.entries[3].start))
        val input = withAccounts.layout
        assertEquals(InputField(null, InputFieldKind.IxLen), at(input.ixLenOffset))
        assertEquals(InputField(null, InputFieldKind.Ix), at(input.ixOffset + 3))
        assertEquals(InputField(null, InputFieldKind.ProgramId), at(input.programIdOffset))
        assertEquals(InputField(null, InputFieldKind.Pointers), at(input.pointersOffset))
        assertNull(l.fieldAt(MM_INPUT_START + input.size.toULong()))
        assertNull(l.fieldAt(MM_STACK_START))
    }

    // filter leaves out regions: here everything but the stack.
    @Test
    fun filter() {
        val l = layout(input = withAccounts)
        val stackOnly = { region: MemoryRegion -> region.kind == RegionKind.Stack }
        assertSame(l.stack, l.findRegion(l.stack.start, 8, store = true, filter = stackOnly))
        assertNull(l.findRegion(l.heap.start, 8, store = false, filter = stackOnly))
        SbpfContext(SbpfComponents(UMachineOptions())).use { ctx ->
            val heap = ctx.mkBv(l.heap.start.toLong(), 64u)
            assertEquals(ctx.trueExpr, l.accessCondition(ctx, heap, 8, store = false))
            assertEquals(ctx.falseExpr, l.accessCondition(ctx, heap, 8, store = false, filter = stackOnly))
        }
    }

    // Keys stay non-negative (the collection compares them as signed) and distinct across slots.
    @Test
    fun keys() {
        assertEquals(0, key(0uL))
        assertEquals((4 shl 28) or 0x10, key(MM_INPUT_START + 0x10uL))
        assertTrue(key(MM_INPUT_START + 0xFFFFFFFuL) > 0, "the last offset of slot 4 is positive")
        assertEquals(key(MM_STACK_START) + 0x40000, key(MM_STACK_START + 0x40000uL))
        assertFailsWith<IllegalArgumentException> { key(MM_INPUT_START + 0x10000000uL) }
        assertFailsWith<IllegalArgumentException> { key(0x500000000uL) }
    }

    // The formula for symbolic addresses agrees with findRegion on every region boundary, width and access kind,
    // input pieces and the gaps of the spare included: on constants KSMT folds it to true or false.
    @Test
    fun accessConditionAgreesWithFindRegion() {
        val l = layout(rodata = 16, input = withAccounts)
        SbpfContext(SbpfComponents(UMachineOptions())).use { ctx ->
            val accesses = l.regions.flatMap { region ->
                listOf(1, 2, 4, 8).flatMap { n -> listOf(false, true).map { store -> Triple(region, n, store) } }
            }
            for ((region, n, store) in accesses) {
                val last = region.end - n.toULong()
                for (addr in listOf(region.start - 1uL, region.start, last, last + 1uL)) {
                    val condition = l.accessCondition(ctx, ctx.mkBv(addr.toLong(), 64u), n, store)
                    check(condition == ctx.trueExpr || condition == ctx.falseExpr) { "not folded: $condition" }
                    val expected = l.findRegion(addr, n, store) != null
                    val probe = "${region.name}, 0x${addr.toString(16)}, $n bytes, store=$store"
                    assertEquals(expected, condition == ctx.trueExpr, probe)
                }
            }
        }
    }

    // The region size is limited by the key: a region past 2^28 bytes could not be addressed.
    @Test
    fun regionMustFitTheSlot() {
        assertFailsWith<IllegalArgumentException> {
            MemoryRegion(RegionKind.Heap, MM_HEAP_START, 0x10000001uL, writable = true)
        }
        MemoryRegion(RegionKind.Heap, MM_HEAP_START, 0x10000000uL, writable = true)
        // A start past the keyed part of the slot: the size bound would wrap around without the start check.
        assertFailsWith<IllegalArgumentException> {
            MemoryRegion(RegionKind.Heap, MM_HEAP_START + 0x10000001uL, 16uL, writable = true)
        }
    }
}
