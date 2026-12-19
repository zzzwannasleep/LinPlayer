package xyz.linplayer.app.core

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 基于 Android Keystore（AES/GCM/NoPadding, 256-bit 不可导出密钥）的插件主密钥封装工具。
 *
 * 封装格式（与 SYNC-DATA-SPEC §3.10.1 对齐）：
 *   [4B magic "LPK2"][12B IV][AES-GCM ciphertext + 16B tag]
 *
 * 设计要点：
 *  - 所有公开方法通过 [Result] 返回或安全兜底，不向外泄漏未捕获异常。
 *  - 通过 [secretKeyProvider] 可注入测试密钥，方便 JVM 单测直接覆盖加解密/篡改/异常路径。
 */
class KeystoreMasterKeyHelper(
    private val alias: String = DEFAULT_ALIAS,
    private val secretKeyProvider: () -> SecretKey = { getOrCreateKeystoreKey(alias) },
    private val logger: (level: String, msg: String) -> Unit = ::defaultLog,
) {
    /**
     * 使用 AES/GCM/NoPadding 封装明文主密钥字节。
     * 失败时记录告警并返回 [Result.failure]，绝不崩溃。
     */
    fun protect(plain: ByteArray): Result<ByteArray> = runCatching {
        require(plain.isNotEmpty()) { "主密钥明文不能为空" }
        val key = secretKeyProvider()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv != null && iv.size == GCM_IV_LEN) {
            "Keystore 生成的 IV 长度异常: ${iv?.size ?: -1}"
        }
        val ciphertext = cipher.doFinal(plain)
        val out = ByteArray(MAGIC.size + GCM_IV_LEN + ciphertext.size)
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
        System.arraycopy(iv, 0, out, MAGIC.size, GCM_IV_LEN)
        System.arraycopy(ciphertext, 0, out, MAGIC.size + GCM_IV_LEN, ciphertext.size)
        out
    }.onFailure { err ->
        logger("W", "protect 失败 (alias=$alias): ${err.message ?: err.javaClass.simpleName}")
    }

    /**
     * 解封由 [protect] 生成的密文块。
     * 对魔法头损坏、长度不足、GCM 验签失败或密钥失效均返回明确的 [Result.failure]。
     */
    fun unprotect(blob: ByteArray): Result<ByteArray> = runCatching {
        val minLen = MAGIC.size + GCM_IV_LEN + GCM_TAG_BYTES
        require(blob.size >= minLen) {
            "主密钥密文长度不足: ${blob.size} < $minLen"
        }
        require(hasMagic(blob)) { "主密钥密文魔法头不匹配" }
        val key = secretKeyProvider()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val spec = GCMParameterSpec(GCM_TAG_BITS, blob, MAGIC.size, GCM_IV_LEN)
        cipher.init(Cipher.DECRYPT_MODE, key, spec)
        cipher.doFinal(blob, MAGIC.size + GCM_IV_LEN, blob.size - MAGIC.size - GCM_IV_LEN)
    }.onFailure { err ->
        val reason = when (err) {
            is AEADBadTagException -> "密文校验失败（可能被篡改或密钥已变化）"
            is KeyPermanentlyInvalidatedException -> "Keystore 密钥已永久失效"
            is UnrecoverableKeyException -> "Keystore 密钥无法恢复"
            is GeneralSecurityException -> "Keystore 安全异常: ${err.message}"
            else -> err.message ?: err.javaClass.simpleName
        }
        logger("W", "unprotect 失败 (alias=$alias): $reason")
    }

    /** 便捷方法：失败时返回 null。 */
    fun protectOrNull(plain: ByteArray): ByteArray? = protect(plain).getOrNull()

    /** 便捷方法：失败时返回 null。 */
    fun unprotectOrNull(blob: ByteArray): ByteArray? = unprotect(blob).getOrNull()

    /** 查询 AndroidKeyStore 中是否已存在对应别名的密钥。 */
    fun hasKey(): Boolean = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        ks.containsAlias(alias)
    }.onFailure { err ->
        logger("W", "hasKey 检查失败 (alias=$alias): ${err.message}")
    }.getOrDefault(false)

    /** 删除 AndroidKeyStore 中对应别名的密钥（用于诊断恢复或单元测试清理）。 */
    fun deleteKey(): Boolean = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        if (ks.containsAlias(alias)) {
            ks.deleteEntry(alias)
        }
        true
    }.onFailure { err ->
        logger("W", "deleteKey 失败 (alias=$alias): ${err.message}")
    }.getOrDefault(false)

    companion object {
        const val TAG = "KeystoreMasterKey"
        const val DEFAULT_ALIAS = "linplayer_plugin_master_v1"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        val MAGIC: ByteArray = "LPK2".toByteArray(Charsets.US_ASCII)

        /** 判断字节数组是否以 LPK2 魔法头开头。 */
        fun hasMagic(blob: ByteArray): Boolean {
            if (blob.size < MAGIC.size) return false
            for (i in MAGIC.indices) {
                if (blob[i] != MAGIC[i]) return false
            }
            return true
        }

        private fun defaultLog(level: String, msg: String) {
            runCatching {
                when (level) {
                    "E" -> Logs.e(TAG, msg)
                    "W" -> Logs.w(TAG, msg)
                    else -> Logs.d(TAG, msg)
                }
            }
        }

        @Synchronized
        internal fun getOrCreateKeystoreKey(alias: String): SecretKey {
            val ks = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
            val existing = ks.getKey(alias, null)
            if (existing is SecretKey) {
                return existing
            }
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .setRandomizedEncryptionRequired(true)
                .build()
            gen.init(spec)
            return gen.generateKey()
        }
    }
}
