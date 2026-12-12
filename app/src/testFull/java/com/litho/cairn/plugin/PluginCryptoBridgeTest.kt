package com.litho.cairn.plugin

import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.KeyPairGenerator
import java.util.Base64
import javax.crypto.Cipher

class PluginCryptoBridgeTest {

    @Test
    fun producesStandardHashesHmacAndAes() {
        val helloHex = PluginCryptoBridge.bytesToHex("hello".toByteArray(Charsets.UTF_8))
        assertEquals("5d41402abc4b2a76b9719d911017c592", PluginCryptoBridge.hashHex("MD5", helloHex))
        assertEquals("aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d", PluginCryptoBridge.hashHex("SHA-1", helloHex))
        assertEquals(
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            PluginCryptoBridge.hashHex("SHA-256", helloHex)
        )

        val keyHex = PluginCryptoBridge.bytesToHex("secret".toByteArray(Charsets.UTF_8))
        assertEquals(
            "88aab3ede8d3adf94d26ab90d3bafd4a2083070c3bcce9c014ee04a443847c0b",
            PluginCryptoBridge.hmacHex("HmacSHA256", keyHex, helloHex)
        )

        val aesKeyHex = PluginCryptoBridge.bytesToHex("0123456789abcdef".toByteArray(Charsets.UTF_8))
        val ivHex = PluginCryptoBridge.bytesToHex("fedcba9876543210".toByteArray(Charsets.UTF_8))
        val plainHex = PluginCryptoBridge.bytesToHex("CairnMusicAudio!".toByteArray(Charsets.UTF_8))

        val cbcCipher = PluginCryptoBridge.aesHex(true, "CBC", "PKCS5Padding", aesKeyHex, ivHex, plainHex)
        val cbcDecrypted = PluginCryptoBridge.aesHex(false, "CBC", "PKCS5Padding", aesKeyHex, ivHex, cbcCipher)
        assertEquals(plainHex, cbcDecrypted)

        val ecbCipher = PluginCryptoBridge.aesHex(true, "ECB", "PKCS5Padding", aesKeyHex, null, plainHex)
        val ecbDecrypted = PluginCryptoBridge.aesHex(false, "ECB", "PKCS5Padding", aesKeyHex, null, ecbCipher)
        assertEquals(plainHex, ecbDecrypted)
    }

    @Test
    fun encryptsWithRsaPublicKeyPemAndBase64() {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(1024)
        val pair = kpg.generateKeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val pem = "-----BEGIN PUBLIC KEY-----\n$pubB64\n-----END PUBLIC KEY-----"

        val plainHex = PluginCryptoBridge.bytesToHex("cairn-secret-123".toByteArray(Charsets.UTF_8))

        val cipherPkcs1Hex = PluginCryptoBridge.rsaEncryptHex(plainHex, pem, "PKCS1Padding")
        val decryptCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply {
            init(Cipher.DECRYPT_MODE, pair.private)
        }
        val decryptedHex = PluginCryptoBridge.bytesToHex(
            decryptCipher.doFinal(PluginCryptoBridge.hexToBytes(cipherPkcs1Hex))
        )
        assertEquals(plainHex, decryptedHex)

        val rawCipherHex = PluginCryptoBridge.rsaEncryptHex(plainHex, pubB64, "NoPadding")
        val rawDecryptCipher = Cipher.getInstance("RSA/ECB/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, pair.private)
        }
        val rawDecrypted = rawDecryptCipher.doFinal(PluginCryptoBridge.hexToBytes(rawCipherHex))
        val unpadded = rawDecrypted.dropWhile { it.toInt() == 0 }.toByteArray()
        assertEquals(plainHex, PluginCryptoBridge.bytesToHex(unpadded))

        // Short input left-zero-padding verification (required by LX Music 2.0 rsaEncrypt / NetEase weapi)
        val shortPlainHex = PluginCryptoBridge.bytesToHex("lx2".toByteArray(Charsets.UTF_8))
        val lxCipherHex = PluginCryptoBridge.rsaEncryptHex(shortPlainHex, pem, "NoPadding")
        assertEquals(256, lxCipherHex.length) // 1024-bit RSA block = 128 bytes = 256 hex chars
        val lxDecrypted = rawDecryptCipher.doFinal(PluginCryptoBridge.hexToBytes(lxCipherHex))
        assertEquals(128, lxDecrypted.size)
        assertEquals(0, lxDecrypted[0].toInt())
        assertEquals(shortPlainHex, PluginCryptoBridge.bytesToHex(lxDecrypted.dropWhile { it.toInt() == 0 }.toByteArray()))
    }

    @Test
    fun compressesAndInflatesZlibAndGeneratesRandomBytes() {
        val randomHex = PluginCryptoBridge.randomBytesHex(16)
        assertEquals(32, randomHex.length)

        val originalHex = PluginCryptoBridge.bytesToHex(
            "CairnMusic LX zlib round-trip payload 1234567890".toByteArray(Charsets.UTF_8)
        )
        val compressed = PluginCryptoBridge.zlibDeflateHex(originalHex)
        val inflated = PluginCryptoBridge.zlibInflateHex(compressed)
        assertEquals(originalHex, inflated)
    }
}
