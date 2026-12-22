package com.lbw597.bilibilianalyzer.data.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.withLock

class InvalidSessdataException : IllegalArgumentException("SESSDATA is empty or contains invalid characters")
class SessionCredentialStoreException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Accepts one raw SESSDATA cookie value or exactly SESSDATA=value, returning only the value. */
object SessdataNormalizer {
    const val MAX_VALUE_CHARS = 4096
    private const val COOKIE_PREFIX = "SESSDATA="

    fun normalize(input: String): String {
        if (input.isEmpty() || input.length > MAX_VALUE_CHARS + COOKIE_PREFIX.length) {
            throw InvalidSessdataException()
        }
        val value = when {
            input.startsWith(COOKIE_PREFIX) -> input.substring(COOKIE_PREFIX.length)
            '=' in input -> throw InvalidSessdataException()
            else -> input
        }
        if (value.isEmpty() || value.length > MAX_VALUE_CHARS || value.any { !isCookieOctet(it) }) {
            throw InvalidSessdataException()
        }
        var index = 0
        while (index < value.length) {
            if (value[index] == '%') {
                if (index + 2 >= value.length || !value[index + 1].isHexDigit() || !value[index + 2].isHexDigit()) {
                    throw InvalidSessdataException()
                }
                index += 3
            } else {
                index++
            }
        }
        return value
    }

    private fun isCookieOctet(char: Char): Boolean {
        val code = char.code
        return code == 0x21 || code in 0x23..0x2b || code in 0x2d..0x3a ||
            code in 0x3c..0x5b || code in 0x5d..0x7e
    }

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}

/** Stores validated JSON atomically; callers must pass a child of Android Context.filesDir. */
class SessionCredentialStore(private val privateDirectory: File) {
    private val directory: Path = privateDirectory.toPath().toAbsolutePath().normalize()
    private val envelopePath: Path = directory.resolve(ENVELOPE_NAME)

    /** Stores only the normalized SESSDATA value; plaintext is never written to disk or logged. */
    fun save(input: String) = withStoreLock {
        val value = SessdataNormalizer.normalize(input)
        val ciphertext = encrypt(value.toByteArray(StandardCharsets.UTF_8))
        atomicReplace(envelopePath, ciphertext)
    }

    /** Returns the decrypted normalized SESSDATA value, or null when no credential is stored. */
    fun load(): String? = withStoreLock {
        if (!Files.exists(envelopePath)) return@withStoreLock null
        val size = try { Files.size(envelopePath) } catch (error: Exception) {
            throw SessionCredentialStoreException("Credential envelope cannot be read", error)
        }
        if (size <= 0 || size > MAX_ENVELOPE_BYTES) {
            throw SessionCredentialStoreException("Credential envelope has an invalid size")
        }
        val bytes = try { Files.readAllBytes(envelopePath) } catch (error: Exception) {
            throw SessionCredentialStoreException("Credential envelope cannot be read", error)
        }
        val decrypted = try { decrypt(bytes) } catch (error: Exception) {
            throw SessionCredentialStoreException("Credential envelope cannot be decrypted", error)
        }
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(decrypted)).toString()
        } catch (error: Exception) {
            throw SessionCredentialStoreException("Credential plaintext is not valid UTF-8", error)
        }
        try {
            val normalized = SessdataNormalizer.normalize(text)
            if (normalized != text) throw InvalidSessdataException()
            normalized
        } catch (error: InvalidSessdataException) {
            throw SessionCredentialStoreException("Stored credential is invalid", error)
        }
    }

    /** Deletes the envelope and its dedicated keystore key. */
    fun clear() = withStoreLock {
        try {
            Files.deleteIfExists(envelopePath)
            val keyStore = loadKeyStore()
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
        } catch (error: Exception) {
            throw SessionCredentialStoreException("Credential could not be cleared", error)
        }
    }

    private fun encrypt(plaintext: ByteArray): ByteArray {
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(AAD)
            val encrypted = cipher.doFinal(plaintext)
            val iv = cipher.iv
            if (iv.size != GCM_IV_BYTES) throw GeneralSecurityException("Unexpected GCM IV size")
            return ByteArrayOutputStream().use { buffer ->
                DataOutputStream(buffer).use { output ->
                    output.write(MAGIC)
                    output.writeByte(iv.size)
                    output.write(iv)
                    output.writeInt(encrypted.size)
                    output.write(encrypted)
                }
                buffer.toByteArray()
            }
        } catch (error: GeneralSecurityException) {
            throw SessionCredentialStoreException("Credential encryption failed", error)
        }
    }

    private fun decrypt(envelope: ByteArray): ByteArray {
        val (iv, ciphertext) = decodeEnvelope(envelope)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getExistingKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD)
            return cipher.doFinal(ciphertext)
        } catch (error: GeneralSecurityException) {
            throw SessionCredentialStoreException("Credential authentication failed", error)
        }
    }

    private fun decodeEnvelope(envelope: ByteArray): Pair<ByteArray, ByteArray> {
        if (envelope.size < MAGIC.size + 1 + GCM_IV_BYTES + 4 + GCM_TAG_BYTES ||
            envelope.size > MAX_ENVELOPE_BYTES
        ) throw SessionCredentialStoreException("Credential envelope has an invalid size")
        try {
            DataInputStream(ByteArrayInputStream(envelope)).use { input ->
                val magic = ByteArray(MAGIC.size)
                input.readFully(magic)
                if (!magic.contentEquals(MAGIC)) throw SessionCredentialStoreException("Unknown credential envelope")
                val ivLength = input.readUnsignedByte()
                if (ivLength != GCM_IV_BYTES) throw SessionCredentialStoreException("Invalid GCM IV size")
                val iv = ByteArray(ivLength)
                input.readFully(iv)
                val encryptedLength = input.readInt()
                if (encryptedLength < GCM_TAG_BYTES || encryptedLength > MAX_ENCRYPTED_BYTES ||
                    encryptedLength != input.available()
                ) throw SessionCredentialStoreException("Invalid encrypted credential length")
                val encrypted = ByteArray(encryptedLength)
                input.readFully(encrypted)
                return iv to encrypted
            }
        } catch (error: SessionCredentialStoreException) {
            throw error
        } catch (error: Exception) {
            throw SessionCredentialStoreException("Malformed credential envelope", error)
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = loadKeyStore()
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        try {
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(AES_KEY_BITS)
                        .setRandomizedEncryptionRequired(true)
                        .build(),
                )
            }.generateKey()
        } catch (error: GeneralSecurityException) {
            throw SessionCredentialStoreException("AndroidKeyStore key creation failed", error)
        }
    }

    private fun getExistingKey(): SecretKey {
        val key = loadKeyStore().getKey(KEY_ALIAS, null) as? SecretKey
        return key ?: throw SessionCredentialStoreException("Credential encryption key is unavailable")
    }

    private fun loadKeyStore(): KeyStore = try {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    } catch (error: Exception) {
        throw SessionCredentialStoreException("AndroidKeyStore is unavailable", error)
    }

    private fun atomicReplace(target: Path, bytes: ByteArray) {
        try {
            Files.createDirectories(directory)
            FileOutputStream(directory.resolve(TEMP_NAME).toFile()).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            try {
                Files.move(
                    directory.resolve(TEMP_NAME), target,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (error: AtomicMoveNotSupportedException) {
                throw SessionCredentialStoreException("Private storage does not support atomic replacement", error)
            }
        } catch (error: Exception) {
            try { Files.deleteIfExists(directory.resolve(TEMP_NAME)) } catch (cleanupError: Exception) {
                error.addSuppressed(cleanupError)
            }
            if (error is SessionCredentialStoreException) throw error
            throw SessionCredentialStoreException("Credential could not be written", error)
        }
    }

    private fun <T> withStoreLock(action: () -> T): T {
        try {
            Files.createDirectories(directory)
            val lockKey = directory.toFile().canonicalPath
            return processLocks.computeIfAbsent(lockKey) { ReentrantLock() }.withLock {
                FileChannel.open(directory.resolve(LOCK_NAME), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                    val fileLock = channel.lock()
                    try { action() } finally { fileLock.release() }
                }
            }
        } catch (error: SessionCredentialStoreException) {
            throw error
        } catch (error: Exception) {
            throw SessionCredentialStoreException("Credential store operation failed", error)
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "bilibili-analyzer-sessdata-aes-gcm-v1"
        const val ENVELOPE_NAME = "sessdata.enc"
        const val TEMP_NAME = "sessdata.enc.tmp"
        const val LOCK_NAME = ".sessdata.lock"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val AES_KEY_BITS = 256
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
        const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        const val MAX_ENCRYPTED_BYTES = SessdataNormalizer.MAX_VALUE_CHARS * 4 + GCM_TAG_BYTES
        const val MAX_ENVELOPE_BYTES = 5 + GCM_IV_BYTES + 4 + MAX_ENCRYPTED_BYTES
        val MAGIC = byteArrayOf(0x42, 0x53, 0x43, 0x31)
        val AAD = byteArrayOf(0x62, 0x69, 0x6c, 0x69, 0x2d, 0x73, 0x65, 0x73, 0x73, 0x64, 0x61, 0x74, 0x61, 0x2d, 0x76, 0x31)
        val processLocks = ConcurrentHashMap<String, ReentrantLock>()
    }
}
