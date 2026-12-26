package org.sbpf.symex.machine.memory

import java.math.BigInteger

// A byte string of a known length (instruction data, account data): the bytes of a concrete run (the runner's
// example) or unknown bytes. The length is always known: it shapes the input layout, and a symbolic length would
// make the addresses of everything after it symbolic too.
sealed interface BytesMode {
    val length: Int

    class Concrete(val bytes: ByteArray) : BytesMode {
        override val length: Int get() = bytes.size
    }

    class Symbolic(override val length: Int) : BytesMode {
        init {
            require(length >= 0) { "negative length $length" }
        }
    }
}

// A scalar field of an account header: a known value or an unknown one. Either way the machine reads it as an input
// symbol; a known value only constrains the symbol.
sealed interface Field<out T> {
    class Concrete<out T>(val value: T) : Field<T>

    data object Symbolic : Field<Nothing>
}

// One account as the runtime serializes it. The fields that shape the layout or the access rights (data length,
// owner, is_writable, executable) are always known; the rest may be symbolic.
class AccountSpec(
    val key: Field<ByteArray>,
    val owner: ByteArray,
    val lamports: Field<ULong>,
    val data: BytesMode,
    val isSigner: Field<Boolean> = Field.Concrete(false),
    val isWritable: Boolean = false,
    val executable: Boolean = false,
) {
    init {
        require(owner.size == InputSpec.PUBKEY_SIZE) { "owner of ${owner.size} bytes" }
        if (key is Field.Concrete) require(key.value.size == InputSpec.PUBKEY_SIZE) { "key of ${key.value.size} bytes" }
    }
}

// An entry of the input: an account serialized in full, or a repeated account, serialized as the index of its first
// entry (serialization.rs:552-584). Flags of a repeated key are ORed over its entries when the message is compiled,
// so the full entry carries them already.
sealed interface InputEntry {
    class Account(val spec: AccountSpec) : InputEntry

    class Duplicate(val of: Int) : InputEntry
}

// Input region of a program run (ABI v1): program id, instruction data and the accounts of the instruction.
class InputSpec(
    val programId: ByteArray,
    val ix: BytesMode,
    val entries: List<InputEntry> = emptyList(),
) {
    init {
        require(programId.size == PUBKEY_SIZE) { "program id of ${programId.size} bytes" }
        require(entries.size <= MAX_ACCOUNTS_PER_INSTRUCTION) { "${entries.size} accounts" }
        val concreteKeys = entries.mapNotNull { ((it as? InputEntry.Account)?.spec?.key as? Field.Concrete)?.value }
        require(concreteKeys.map { it.toList() }.toSet().size == concreteKeys.size) {
            "two full entries with the same key: the second must be a duplicate"
        }
        entries.forEachIndexed { index, entry ->
            if (entry is InputEntry.Duplicate) {
                require(entry.of in 0 until index && entries[entry.of] is InputEntry.Account) {
                    "entry $index duplicates ${entry.of}, which is not an earlier full account"
                }
            }
        }
    }

    val layout: InputLayout = InputLayout(this)

    // can_data_be_changed (instruction_accounts.rs:338-348): the program may write the data of a writable account it
    // owns; anything else fails in the VM.
    fun canChangeData(account: AccountSpec): Boolean = account.isWritable && account.owner.contentEquals(programId)

    companion object {
        const val PUBKEY_SIZE = 32

        // instruction.rs: the runtime rejects more.
        const val MAX_ACCOUNTS_PER_INSTRUCTION = 255

        // No accounts, no instruction data, zero program id: enough for programs that read nothing from the input.
        val EMPTY = InputSpec(ByteArray(PUBKEY_SIZE), BytesMode.Concrete(ByteArray(0)))
    }
}

// Offsets inside the input region (from MM_INPUT_START), as serialize_parameters_for_abiv1 lays it out with
// direct mapping and SIMD-0449 (serialization.rs:490-611, memory-notes.md 3):
//
//   0    u64  number of entries
//   8    entries: a full account (header, data, realloc spare, pad8, rent_epoch) or a duplicate (8 bytes)
//        u64  length of instruction data
//        instruction data                 <- r2
//        program id (32 bytes)
//        zero padding to 8 bytes, then one u64 per entry: the address of the entry (a duplicate's is its original's)
class InputLayout(private val spec: InputSpec) {
    sealed interface Entry {
        val start: Int
        val end: Int
    }

    // A full account: `entry` is its index among the input entries, `account` what the runtime serializes.
    class AccountEntry(override val start: Int, val entry: Int, val account: AccountSpec) : Entry {
        val dataLength: Int get() = account.data.length

        // 0xFF, is_signer, is_writable, executable, then 4 bytes the entrypoint uses for the original data length.
        val flags: Int get() = start
        val key: Int get() = start + 8
        val owner: Int get() = start + 40
        val lamports: Int get() = start + 72
        val dataLen: Int get() = start + 80
        val data: Int get() = start + HEADER_SIZE

        // The realloc spare follows the data; the VM maps no region there. The data and the spare are the account's
        // address space, [data, spaceEnd).
        val spare: Int get() = data + dataLength
        val spaceEnd: Int get() = spare + MAX_PERMITTED_DATA_INCREASE
        val rentEpoch: Int get() = spaceEnd + pad8(dataLength)
        override val end: Int get() = rentEpoch + 8
    }

    class DuplicateEntry(override val start: Int, val of: Int) : Entry {
        override val end: Int get() = start + 8
    }

    val entries: List<Entry>
    val ixLenOffset: Int

    init {
        var offset = 8
        entries = spec.entries.mapIndexed { index, entry ->
            val laid = when (entry) {
                is InputEntry.Account -> AccountEntry(offset, index, entry.spec)
                is InputEntry.Duplicate -> DuplicateEntry(offset, entry.of)
            }
            offset = laid.end
            laid
        }
        ixLenOffset = offset
    }

    // The full accounts, in the order of their entries: the input's accounts without duplicates.
    val accounts: List<AccountEntry> = entries.filterIsInstance<AccountEntry>()

    val ixOffset: Int get() = ixLenOffset + 8
    val programIdOffset: Int get() = ixOffset + spec.ix.length
    val pointersOffset: Int get() = padTo8(programIdOffset + InputSpec.PUBKEY_SIZE)
    val size: Int get() = pointersOffset + 8 * entries.size

    // The full account an entry stands for: itself, or the original of a duplicate.
    fun accountOf(index: Int): AccountEntry = when (val entry = entries[index]) {
        is AccountEntry -> entry
        is DuplicateEntry -> entries[entry.of] as AccountEntry
    }

    // Byte strings that come from the input array: the instruction data and the data of every full account.
    val inputRanges: List<IntRange>
        get() = listOf(ixOffset until ixOffset + spec.ix.length) +
            accounts.map { it.data until it.spare }

    // Bytes with known values: the whole region except the input ranges and the account fields read as symbols
    // (is_signer, key, lamports), which are left as zeros here and must be skipped by the caller (see isKnown).
    fun layoutBytes(): ByteArray = ByteArray(size).also { bytes ->
        putU64(bytes, 0, entries.size.toULong())
        entries.forEachIndexed { index, laid ->
            when (laid) {
                is AccountEntry -> {
                    val account = laid.account
                    bytes[laid.flags] = NON_DUP_MARKER
                    bytes[laid.flags + 2] = account.isWritable.toByte()
                    bytes[laid.flags + 3] = account.executable.toByte()
                    account.owner.copyInto(bytes, laid.owner)
                    putU64(bytes, laid.dataLen, laid.dataLength.toULong())
                    putU64(bytes, laid.rentEpoch, ULong.MAX_VALUE)
                }
                is DuplicateEntry -> bytes[laid.start] = laid.of.toByte()
            }
            putU64(bytes, pointersOffset + 8 * index, MM_INPUT_START + entries[index].pointee().toULong())
        }
        putU64(bytes, ixLenOffset, spec.ix.length.toULong())
        spec.programId.copyInto(bytes, programIdOffset)
    }

    // Whether the byte at offset is a layout constant: not instruction data, not account data, not a field read as
    // a symbol.
    fun isKnown(offset: Int): Boolean {
        if (inputRanges.any { offset in it }) return false
        val laid = entries.firstOrNull { offset >= it.start && offset < it.end } as? AccountEntry ?: return true
        val symbol = offset == laid.flags + 1 ||
            offset in laid.key until laid.owner ||
            offset in laid.lamports until laid.dataLen
        return !symbol
    }

    // What the byte at offset is. Fields of an account carry its entry index; the rest belongs to no entry.
    fun fieldAt(offset: Int): InputField {
        require(offset in 0 until size) { "offset $offset is outside the input of $size bytes" }
        val entryIndex = entries.indexOfFirst { offset >= it.start && offset < it.end }
        if (entryIndex >= 0) {
            val kind = when (val laid = entries[entryIndex]) {
                is DuplicateEntry -> InputFieldKind.Duplicate
                is AccountEntry -> when {
                    offset < laid.key -> InputFieldKind.Flags
                    offset < laid.owner -> InputFieldKind.Key
                    offset < laid.lamports -> InputFieldKind.Owner
                    offset < laid.dataLen -> InputFieldKind.Lamports
                    offset < laid.data -> InputFieldKind.DataLen
                    offset < laid.spare -> InputFieldKind.Data
                    offset < laid.spaceEnd -> InputFieldKind.Spare
                    offset < laid.rentEpoch -> InputFieldKind.Padding
                    else -> InputFieldKind.RentEpoch
                }
            }
            return InputField(entryIndex, kind)
        }
        val kind = when {
            offset < 8 -> InputFieldKind.Count
            offset < ixOffset -> InputFieldKind.IxLen
            offset < programIdOffset -> InputFieldKind.Ix
            offset < programIdOffset + InputSpec.PUBKEY_SIZE -> InputFieldKind.ProgramId
            offset < pointersOffset -> InputFieldKind.Padding
            else -> InputFieldKind.Pointers
        }
        return InputField(null, kind)
    }

    // The entry a pointer of the SIMD-0449 array points to: the entry itself, or the original of a duplicate.
    private fun Entry.pointee(): Int = when (this) {
        is AccountEntry -> start
        is DuplicateEntry -> entries[of].start
    }

    companion object {
        const val HEADER_SIZE = 88

        // solana-program-entrypoint: room for the account data to grow by.
        const val MAX_PERMITTED_DATA_INCREASE = 10240

        private const val NON_DUP_MARKER: Byte = -1

        fun pad8(size: Int) = (8 - size % 8) % 8

        private fun padTo8(size: Int) = size + pad8(size)

        private fun Boolean.toByte(): Byte = if (this) 1 else 0

        private fun putU64(bytes: ByteArray, offset: Int, value: ULong) {
            for (i in 0 until 8) bytes[offset + i] = (value shr (8 * i)).toByte()
        }
    }
}

// A field of the input region: Flags covers the 8 bytes before the key (0xFF, is_signer, is_writable, executable and
// the 4 bytes the entrypoint uses), Padding the pad8 before rent_epoch and before the account pointers.
enum class InputFieldKind {
    Count,
    Flags,
    Key,
    Owner,
    Lamports,
    DataLen,
    Data,
    Spare,
    Padding,
    RentEpoch,
    Duplicate,
    IxLen,
    Ix,
    ProgramId,
    Pointers,
}

// entry is the index of the input entry the field belongs to, null for the fields outside entries.
data class InputField(val entry: Int?, val kind: InputFieldKind)

internal const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

internal fun encodeBase58(bytes: ByteArray): String {
    val digits = StringBuilder()
    var number = BigInteger(1, bytes)
    val radix = BigInteger.valueOf(58)
    while (number.signum() > 0) {
        val (quotient, remainder) = number.divideAndRemainder(radix)
        digits.append(BASE58_ALPHABET[remainder.toInt()])
        number = quotient
    }
    return "1".repeat(bytes.takeWhile { it == 0.toByte() }.size) + digits.reverse()
}

// Base58 as Solana uses it for public keys: big-endian base-58 number, each leading '1' is a leading zero byte.
fun decodeBase58(text: String): ByteArray {
    var number = BigInteger.ZERO
    for (char in text) {
        val digit = BASE58_ALPHABET.indexOf(char)
        require(digit >= 0) { "not a base58 string: $text" }
        number = number.multiply(BigInteger.valueOf(58)).add(BigInteger.valueOf(digit.toLong()))
    }
    val leadingZeros = text.takeWhile { it == '1' }.length
    // toByteArray is two's complement: a leading sign byte appears when the high bit is set.
    val digits = number.toByteArray().dropWhile { it == 0.toByte() }
    return ByteArray(leadingZeros) + digits.toByteArray()
}

// Hex as the runner writes byte strings: two digits per byte, either case.
fun decodeHex(text: String): ByteArray {
    require(text.length % 2 == 0 && text.all { it in "0123456789abcdefABCDEF" }) { "not hex: $text" }
    return text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
