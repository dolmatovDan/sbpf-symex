package org.sbpf.symex.machine.memory

import org.sbpf.symex.machine.PROGRAM_ID
import org.sbpf.symex.machine.entryRegisters
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The input region as serialize_parameters_for_abiv1 lays it out (memory-notes.md, 3). The offsets of the
// instruction data below are r2 values the runner reported for the same accounts (memory-notes.md, 3.1).
class InputLayoutTest {
    private fun spec(ix: ByteArray, entries: List<InputEntry> = emptyList()) =
        InputSpec(PROGRAM_ID, BytesMode.Concrete(ix), entries)

    // Full entries are distinct accounts: every one gets its own key.
    private var keys = 0

    private fun account(data: Int = 0, writable: Boolean = false, owner: ByteArray = ByteArray(32)) =
        InputEntry.Account(
            AccountSpec(
                key = Field.Concrete(ByteArray(32) { keys.toByte() }.also { keys++ }),
                owner = owner,
                lamports = Field.Concrete(1_000_000uL),
                data = BytesMode.Concrete(ByteArray(data) { (it + 1).toByte() }),
                isWritable = writable,
            ),
        )

    private fun u64(bytes: ByteArray, offset: Int): ULong =
        (0 until 8).fold(0uL) { acc, i -> acc or ((bytes[offset + i].toULong() and 0xFFuL) shl (8 * i)) }

    // Header + ix + program id, padded to 8 bytes (serialization.rs:539-541): the padding is where the empty
    // account pointer array starts.
    @Test
    fun sizeIsPadded() {
        assertEquals(48, spec(ByteArray(0)).layout.size)
        assertEquals(56, spec(ByteArray(1)).layout.size)
        assertEquals(56, spec(ByteArray(8)).layout.size)
        assertEquals(64, spec(ByteArray(9)).layout.size)
    }

    // Account count 0, ix length, ix bytes left out, program id after ix, zero padding.
    @Test
    fun layoutWithoutAccounts() {
        val s = spec(ByteArray(3) { 0x55 })
        val bytes = s.layout.layoutBytes()
        assertEquals(16, s.layout.ixOffset)
        assertEquals(19, s.layout.programIdOffset)
        assertContentEquals(ByteArray(8), bytes.copyOfRange(0, 8))
        assertContentEquals(byteArrayOf(3, 0, 0, 0, 0, 0, 0, 0), bytes.copyOfRange(8, 16))
        assertContentEquals(ByteArray(3), bytes.copyOfRange(16, 19), "ix bytes are not layout")
        assertContentEquals(s.programId, bytes.copyOfRange(19, 51))
        assertContentEquals(ByteArray(5), bytes.copyOfRange(51, 56))
        assertEquals(listOf(16, 17, 18), (0 until s.layout.size).filter { !s.layout.isKnown(it) })
    }

    @Test
    fun symbolicIxHasTheSameLayout() {
        val concrete = spec(ByteArray(5))
        val symbolic = InputSpec(concrete.programId, BytesMode.Symbolic(5))
        assertEquals(concrete.layout.size, symbolic.layout.size)
        assertContentEquals(concrete.layout.layoutBytes(), symbolic.layout.layoutBytes())
    }

    // native-cpi/transfer: three accounts without data, 9 bytes of ix; r2 = 0x4_0000_7930.
    @Test
    fun threeEmptyAccounts() {
        val s = spec(ByteArray(9), List(3) { account() })
        assertEquals(0x7930, s.layout.ixOffset)
        assertEquals(MM_INPUT_START + 0x7930uL, entryRegisters(s)[2])
    }

    // anchor-basic/increment: data of 48 and 0 bytes; r2 = 0x4_0000_5100.
    @Test
    fun accountsWithData() {
        val s = spec(ByteArray(16), listOf(account(data = 48), account()))
        assertEquals(0x5100, s.layout.ixOffset)
    }

    // A full account, its duplicate and another full account: r2 = 0x4_0000_50d8 with empty ix; the duplicate takes
    // 8 bytes and its pointer is the original's.
    @Test
    fun duplicate() {
        val s = spec(ByteArray(0), listOf(account(), InputEntry.Duplicate(0), account()))
        val layout = s.layout
        assertEquals(0x50d8, layout.ixOffset)
        val bytes = layout.layoutBytes()
        assertEquals(10344, layout.entries[1].start)
        assertContentEquals(ByteArray(8), bytes.copyOfRange(10344, 10352), "index of the first entry, then zeros")
        assertEquals(
            listOf(8, 8, 10352).map { MM_INPUT_START + it.toULong() },
            List(3) {
                u64(bytes, layout.pointersOffset + 8 * it)
            },
        )
        assertEquals(layout.entries[0], layout.accountOf(1))
    }

    // The accounts-read example of sbpf-ir: offsets the asm program reads at (tests/programs/asm/accounts-read.s).
    @Test
    fun accountsReadExample() {
        val s = spec(ByteArray(8), listOf(account(), InputEntry.Duplicate(0), account(data = 5)))
        val layout = s.layout
        val b = layout.entries[2] as InputLayout.AccountEntry
        assertEquals(10352, b.start)
        assertEquals(10432, b.dataLen)
        assertEquals(10440, b.data)
        assertEquals(10445, b.spare)
        assertEquals(20688, b.rentEpoch, "data, spare and pad8 = 3")
        assertEquals(20704, layout.ixOffset)
        assertEquals(20712, layout.programIdOffset)
        assertEquals(20744, layout.pointersOffset)
        assertEquals(20768, layout.size)
        val bytes = layout.layoutBytes()
        assertEquals(3uL, u64(bytes, 0))
        assertEquals(5uL, u64(bytes, b.dataLen))
        assertEquals(ULong.MAX_VALUE, u64(bytes, b.rentEpoch), "rent_epoch is always u64::MAX")
        assertEquals(0xFFuL, u64(bytes, b.flags), "0xFF, not a signer, not writable, not executable")
        assertEquals(8uL, u64(bytes, layout.ixLenOffset))
    }

    // Flags, owner and data length are layout; data bytes and symbolic fields are not.
    @Test
    fun knownBytes() {
        val symbolic = InputEntry.Account(
            AccountSpec(
                key = Field.Symbolic,
                owner = ByteArray(32) { 9 },
                lamports = Field.Symbolic,
                data = BytesMode.Symbolic(4),
                isSigner = Field.Symbolic,
                isWritable = true,
            ),
        )
        val layout = spec(ByteArray(0), listOf(symbolic)).layout
        val a = layout.entries[0] as InputLayout.AccountEntry
        val bytes = layout.layoutBytes()
        assertTrue(layout.isKnown(a.flags))
        assertFalse(layout.isKnown(a.flags + 1), "is_signer")
        assertTrue(layout.isKnown(a.flags + 2))
        assertEquals(1, bytes[a.flags + 2].toInt(), "is_writable")
        assertFalse((a.key until a.owner).any { layout.isKnown(it) })
        assertTrue((a.owner until a.lamports).all { layout.isKnown(it) })
        assertContentEquals(ByteArray(32) { 9 }, bytes.copyOfRange(a.owner, a.lamports))
        assertFalse((a.lamports until a.dataLen).any { layout.isKnown(it) })
        assertTrue((a.dataLen until a.data).all { layout.isKnown(it) })
        assertFalse((a.data until a.spare).any { layout.isKnown(it) })
        assertEquals(listOf(a.data until a.spare), layout.inputRanges.drop(1))
    }

    @Test
    fun canChangeData() {
        fun can(writable: Boolean, owner: ByteArray) =
            spec(ByteArray(0)).canChangeData((account(writable = writable, owner = owner)).spec)
        assertTrue(can(writable = true, owner = PROGRAM_ID))
        assertFalse(can(writable = false, owner = PROGRAM_ID))
        assertFalse(can(writable = true, owner = ByteArray(32)))
    }

    @Test
    fun sameKeyTwiceIsADuplicate() {
        val key = Field.Concrete(ByteArray(32) { 7 })
        val same = InputEntry.Account(AccountSpec(key, ByteArray(32), Field.Symbolic, BytesMode.Symbolic(0)))
        assertFailsWith<IllegalArgumentException> { spec(ByteArray(0), listOf(same, same)) }
    }

    @Test
    fun duplicateMustFollowAFullAccount() {
        assertFailsWith<IllegalArgumentException> { spec(ByteArray(0), listOf(InputEntry.Duplicate(0))) }
        assertFailsWith<IllegalArgumentException> {
            spec(ByteArray(0), listOf(account(), InputEntry.Duplicate(0), InputEntry.Duplicate(1)))
        }
    }

    @Test
    fun base58() {
        assertContentEquals(ByteArray(32), decodeBase58("11111111111111111111111111111111"))
        // Program id of the asm examples (tests/examples/asm/*.json), decoded independently.
        val expected = decodeHex("02879ec7db2452f36ecb30409edc8f2bfc63cadbab47a073fbfe440000000000")
        assertContentEquals(expected, decodeBase58("Asm1111111111111111111111111111111111111111"))
        assertFailsWith<IllegalArgumentException> { decodeBase58("0") }
    }

    @Test
    fun hex() {
        assertContentEquals(byteArrayOf(0x01, 0xAB.toByte(), 0xcd.toByte()), decodeHex("01ABcd"))
        assertContentEquals(ByteArray(0), decodeHex(""))
        assertFailsWith<IllegalArgumentException> { decodeHex("0") }
        assertFailsWith<IllegalArgumentException> { decodeHex("zz") }
    }
}
