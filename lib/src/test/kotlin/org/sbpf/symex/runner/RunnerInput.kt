package org.sbpf.symex.runner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.sbpf.symex.machine.memory.BASE58_ALPHABET
import org.sbpf.symex.result.ConcreteInput
import java.math.BigInteger

// Each instruction entry is a full account in the runner JSON, including repeated keys.
internal fun ConcreteInput.toRunnerJson() = buildJsonObject {
    put("program_id", programId.base58())
    put("instruction_data", instructionData.toHexString())
    putJsonArray("accounts") {
        for (entry in accounts) {
            val state = entry.state
            addJsonObject {
                put("key", state.key.base58())
                put("owner", state.owner.base58())
                put("lamports", Json.encodeToJsonElement(state.lamports))
                put("data", state.data.toHexString())
                put("executable", state.executable)
                put("is_signer", entry.isSigner)
                put("is_writable", entry.isWritable)
            }
        }
    }
}

// The magnitude is unsigned and big-endian. Each leading zero byte contributes a '1', even for the all-zero key.
private fun ByteArray.base58(): String {
    val radix = BigInteger.valueOf(BASE58_ALPHABET.length.toLong())
    var number = BigInteger(1, this)
    return buildString {
        while (number.signum() != 0) {
            val (quotient, digit) = number.divideAndRemainder(radix)
            append(BASE58_ALPHABET[digit.toInt()])
            number = quotient
        }
        for (byte in this@base58) {
            if (byte != 0.toByte()) break
            append('1')
        }
        reverse()
    }
}
