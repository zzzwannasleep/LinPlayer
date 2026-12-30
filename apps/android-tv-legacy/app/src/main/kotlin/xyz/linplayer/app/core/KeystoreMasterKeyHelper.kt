package xyz.linplayer.app.core

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import androidx.annotation.RequiresApi
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 基于 Android Keystore（API 23+：AES/GCM/NoPadding, 256-bit 不可导出密钥）的主密钥封装工具；
 * 在 Android 5.0–5.1（API 21–22）上 `KeyGenParameterSpec` 不可用，自动回退到应用私有目录
 * `filesDir` 下的 32 字节随机 AES-256 密钥文件（强制 `0600` 权限）。
 *
 * 封装格式（与 SYNC-DATA-SPEC §3.10.1 对齐）：
 *   [4B magic "LPK2"][12B IV][AES-GCM ciphertext + 16B tag]
 */
class KeystoreMasterKeyHelper(
    private val alias: String = DEFAULT_ALIAS,
    private val fallbackDir: File? = appFallbackDir,
    private val secretKeyProvider: () -> SecretKey = { getOrCreateKey(alias, fallbackDir) },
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
            "生成的 IV 长度异常: ${iv?.size ?: -1}"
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
        val reason = when {
            err is AEADBadTagException -> "密文校验失败（可能被篡改或密钥已变化）"
            err.javaClass.name == "android.security.keystore.KeyPermanentlyInvalidatedException" ->
                "Keystore 密钥已永久失效"
            err is UnrecoverableKeyException -> "Keystore 密钥无法恢复"
            err is GeneralSecurityException -> "Keystore 安全异常: ${err.message}"
            else -> err.message ?: err.javaClass.simpleName
        }
        logger("W", "unprotect 失败 (alias=$alias): $reason")
    }

    fun protectOrNull(plain: ByteArray): ByteArray? = protect(plain).getOrNull()

    fun unprotectOrNull(blob: ByteArray): ByteArray? = unprotect(blob).getOrNull()

    /** 查询对应别名的密钥是否已存在（API 23+ 查 AndroidKeyStore，API 21–22 查私有密钥文件）。 */
    fun hasKey(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val ks = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
            ks.containsAlias(alias)
        } else {
            val f = legacyKeyFile(alias, fallbackDir)
            f.isFile && f.length() == KEY_SIZE_BYTES.toLong()
        }
    }.onFailure { err ->
        logger("W", "hasKey 检查失败 (alias=$alias): ${err.message}")
    }.getOrDefault(false)

    /** 删除对应别名的密钥（用于诊断恢复或单元测试清理）。 */
    fun deleteKey(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val ks = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias)
            }
        } else {
            val f = legacyKeyFile(alias, fallbackDir)
            if (f.exists()) f.delete()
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
        private const val KEY_SIZE_BYTES = KEY_SIZE_BITS / 8
        const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        val MAGIC: ByteArray = "LPK2".toByteArray(Charsets.US_ASCII)

        @Volatile
        private var appFallbackDir: File? = null

        /** 由 `TvLegacyApp.onCreate()` 初始化，供 API 21–22 回退密钥定位 `filesDir`。 */
        fun init(context: Context) {
            appFallbackDir = context.applicationContext.filesDir
        }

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
        internal fun getOrCreateKey(alias: String, fallbackDir: File?): SecretKey {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Api23Keystore.getOrCreateKey(alias)
            } else {
                getOrCreateLegacyFileKey(alias, fallbackDir)
            }
        }

        private fun legacyKeyFile(alias: String, fallbackDir: File?): File {
            val dir = fallbackDir ?: appFallbackDir
                ?: error("API 21–22 主密钥回退需要有效的 filesDir，请先调用 KeystoreMasterKeyHelper.init(context)")
            val safeAlias = alias.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            return File(dir, ".lp_mk_$safeAlias.bin")
        }

        private fun getOrCreateLegacyFileKey(alias: String, fallbackDir: File?): SecretKey {
            val file = legacyKeyFile(alias, fallbackDir)
            if (file.isFile && file.length() == KEY_SIZE_BYTES.toLong()) {
                val raw = file.readBytes()
                if (raw.size == KEY_SIZE_BYTES) {
                    return SecretKeySpec(raw, "AES")
                }
            }
            val raw = ByteArray(KEY_SIZE_BYTES)
            SecureRandom().nextBytes(raw)
            file.parentFile?.mkdirs()
            file.writeBytes(raw)
            enforceOwnerOnlyPermissions(file)
            return SecretKeySpec(raw, "AES")
        }

        private fun enforceOwnerOnlyPermissions(file: File) {
            runCatching {
                // 0600 (octal) = 384 = 0x180: 仅应用自身可读写
                Os.chmod(file.absolutePath, 0x180)
            }.onFailure {
                runCatching {
                    file.setReadable(false, false)
                    file.setWritable(false, false)
                    file.setExecutable(false, false)
                    file.setReadable(true, true)
                    file.setWritable(true, true)
                }
            }
        }

        @RequiresApi(Build.VERSION_CODES.M)
        private object Api23Keystore {
            fun getOrCreateKey(alias: String): SecretKey {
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
}
