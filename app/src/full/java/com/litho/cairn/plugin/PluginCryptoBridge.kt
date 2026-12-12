package com.litho.cairn.plugin

import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JVM cryptographic primitives backing the JS `crypto-js` shim via QuickJS bridge.
 * Passes hex-encoded payloads between JS and Kotlin to avoid binary encoding pitfalls.
 */
object PluginCryptoBridge {

    fun hashHex(algorithm: String, dataHex: String): String {
        val jcaAlgo = when (algorithm.uppercase()) {
            "MD5" -> "MD5"
            "SHA1", "SHA-1" -> "SHA-1"
            "SHA256", "SHA-256" -> "SHA-256"
            "SHA512", "SHA-512" -> "SHA-512"
            else -> throw IllegalArgumentException("Unsupported hash algorithm: $algorithm")
        }
        val bytes = hexToBytes(dataHex)
        val digest = MessageDigest.getInstance(jcaAlgo).digest(bytes)
        return bytesToHex(digest)
    }

    fun hmacHex(algorithm: String, keyHex: String, dataHex: String): String {
        val jcaAlgo = when (algorithm.uppercase()) {
            "HMACMD5", "MD5" -> "HmacMD5"
            "HMACSHA1", "SHA1", "SHA-1" -> "HmacSHA1"
            "HMACSHA256", "SHA256", "SHA-256" -> "HmacSHA256"
            "HMACSHA512", "SHA512", "SHA-512" -> "HmacSHA512"
            else -> throw IllegalArgumentException("Unsupported HMAC algorithm: $algorithm")
        }
        val keyBytes = hexToBytes(keyHex)
        val dataBytes = hexToBytes(dataHex)
        val mac = Mac.getInstance(jcaAlgo)
        mac.init(SecretKeySpec(keyBytes, jcaAlgo))
        return bytesToHex(mac.doFinal(dataBytes))
    }

    fun aesHex(
        encrypt: Boolean,
        mode: String,
        padding: String,
        keyHex: String,
        ivHex: String?,
        dataHex: String
    ): String {
        val normalizedMode = when (mode.uppercase()) {
            "CBC" -> "CBC"
            "ECB" -> "ECB"
            "CTR" -> "CTR"
            else -> throw IllegalArgumentException("Unsupported AES mode: $mode")
        }
        val normalizedPadding = padding.uppercase()
        val isZeroPadding = normalizedPadding == "ZEROPADDING"
        val jcaPadding = when (normalizedPadding) {
            "PKCS7", "PKCS5", "PKCS5PADDING", "PKCS7PADDING" -> "PKCS5Padding"
            "NOPADDING", "ZEROPADDING" -> "NoPadding"
            else -> throw IllegalArgumentException("Unsupported AES padding: $padding")
        }
        val effectivePadding = if (normalizedMode == "CTR") "NoPadding" else jcaPadding

        val keyBytes = hexToBytes(keyHex)
        val rawData = hexToBytes(dataHex)
        val inputBytes = if (encrypt && isZeroPadding && normalizedMode != "CTR") {
            applyZeroPadding(rawData, AES_BLOCK_SIZE)
        } else {
            rawData
        }

        val cipher = Cipher.getInstance("AES/$normalizedMode/$effectivePadding")
        val keySpec = SecretKeySpec(keyBytes, "AES")
        val opMode = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE

        if (normalizedMode == "ECB") {
            cipher.init(opMode, keySpec)
        } else {
            val ivBytes = if (!ivHex.isNullOrBlank()) {
                val rawIv = hexToBytes(ivHex)
                if (rawIv.size == AES_BLOCK_SIZE) rawIv else rawIv.copyOf(AES_BLOCK_SIZE)
            } else {
                ByteArray(AES_BLOCK_SIZE)
            }
            cipher.init(opMode, keySpec, IvParameterSpec(ivBytes))
        }

        val output = cipher.doFinal(inputBytes)
        val finalBytes = if (!encrypt && isZeroPadding && normalizedMode != "CTR") {
            stripZeroPadding(output)
        } else {
            output
        }
        return bytesToHex(finalBytes)
    }

    /**
     * Encrypts hex payload with an X.509 RSA public key (PEM or raw Base64).
     * Supported [padding]: `NoPadding` (for raw textbook/weapi RSA), `PKCS1Padding`, `OAEP`.
     */
    fun rsaEncryptHex(
        dataHex: String,
        publicKeyPemOrBase64: String,
        padding: String = "NoPadding"
    ): String {
        val jcaPadding = when (padding.uppercase().trim()) {
            "", "NONE", "NOPADDING" -> "NoPadding"
            "PKCS1", "PKCS1PADDING" -> "PKCS1Padding"
            "OAEP", "OAEPWITHSHA-256ANDMGF1PADDING" -> "OAEPWithSHA-256AndMGF1Padding"
            else -> throw IllegalArgumentException("Unsupported RSA padding: $padding")
        }
        val keyBytes = decodePemOrBase64Key(publicKeyPemOrBase64)
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(keyBytes))
        val rawInput = hexToBytes(dataHex)
        val blockInput = if (jcaPadding == "NoPadding" && publicKey is RSAPublicKey) {
            val keyLen = (publicKey.modulus.bitLength() + 7) / 8
            if (rawInput.size < keyLen) {
                ByteArray(keyLen).also { padded ->
                    System.arraycopy(rawInput, 0, padded, keyLen - rawInput.size, rawInput.size)
                }
            } else {
                rawInput
            }
        } else {
            rawInput
        }
        val cipher = Cipher.getInstance("RSA/ECB/$jcaPadding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        return bytesToHex(cipher.doFinal(blockInput))
    }

    fun randomBytesHex(size: Int): String {
        val safeSize = size.coerceIn(0, 4096)
        if (safeSize == 0) return ""
        val buf = ByteArray(safeSize)
        SecureRandom().nextBytes(buf)
        return bytesToHex(buf)
    }

    fun zlibInflateHex(dataHex: String): String {
        val input = hexToBytes(dataHex)
        if (input.isEmpty()) return ""
        val inflater = Inflater()
        return try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                total += count
                require(total <= MAX_ZLIB_BYTES) { "Zlib inflate exceeded limit" }
                out.write(buf, 0, count)
            }
            bytesToHex(out.toByteArray())
        } finally {
            inflater.end()
        }
    }

    fun zlibDeflateHex(dataHex: String): String {
        val input = hexToBytes(dataHex)
        if (input.isEmpty()) return ""
        val deflater = Deflater()
        return try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count == 0) break
                out.write(buf, 0, count)
            }
            bytesToHex(out.toByteArray())
        } finally {
            deflater.end()
        }
    }

    private fun decodePemOrBase64Key(raw: String): ByteArray {
        val cleaned = raw
            .replace(Regex("-----[A-Z0-9 ]+-----"), "")
            .replace(Regex("\\s+"), "")
        require(cleaned.isNotEmpty()) { "RSA public key is empty" }
        return decodeBase64Pure(cleaned)
    }

    private fun decodeBase64Pure(input: String): ByteArray {
        val out = ArrayList<Byte>(input.length * 3 / 4)
        var buffer = 0
        var bitsLeft = 0
        for (ch in input) {
            if (ch == '=') break
            val val6 = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> continue
            }
            buffer = (buffer shl 6) or val6
            bitsLeft += 6
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer ushr bitsLeft) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.isEmpty()) return ByteArray(0)
        require(clean.length % 2 == 0) { "Hex string must have even length" }
        val out = ByteArray(clean.length / 2)
        var i = 0
        while (i < clean.length) {
            val hi = clean[i].digitToInt(16)
            val lo = clean[i + 1].digitToInt(16)
            out[i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return out
    }

    fun bytesToHex(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_DIGITS[v ushr 4])
            sb.append(HEX_DIGITS[v and 0x0F])
        }
        return sb.toString()
    }

    private fun applyZeroPadding(data: ByteArray, blockSize: Int): ByteArray {
        val rem = data.size % blockSize
        if (rem == 0 && data.isNotEmpty()) return data
        val paddedLen = if (data.isEmpty()) blockSize else data.size + (blockSize - rem)
        return data.copyOf(paddedLen)
    }

    private fun stripZeroPadding(data: ByteArray): ByteArray {
        var end = data.size
        while (end > 0 && data[end - 1].toInt() == 0) {
            end--
        }
        return data.copyOf(end)
    }

    private const val AES_BLOCK_SIZE = 16
    private const val MAX_ZLIB_BYTES = 8 * 1024 * 1024
    private const val HEX_DIGITS = "0123456789abcdef"
}
