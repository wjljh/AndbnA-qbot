package com.wjljh.andbna.local

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableEntryException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 落盘加密：Android Keystore 里的 AES-256/GCM 密钥，别名固定，私钥不出 TEE。
 *
 * 存的东西一律带前缀 [PREFIX]，方便和旧明文区分：
 *   enc:v1:<base64(iv(12) + ciphertext + tag(16))>
 * 读的时候没有前缀 = 旧明文 → 原样返回并立刻加密写回（[readPref] / [open] 负责）。
 *
 * 这一层只管「字符串进、字符串出」，业务代码拿到的永远是明文。
 */
object SecureStore {

    private const val TAG = "SecureStore"
    private const val PREFIX = "enc:v1:"
    private const val ALIAS = "andbna_secret_v1"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    /** 这些 SharedPreferences 键是密钥类字段，读写都走本对象 */
    val SECRET_PREF_KEYS = setOf("llm_key", "local_secret", "token", "search_auth", "grok_auth")

    /** 判断键名是否属于加密密钥类偏好键（含按 id 存的多 HTTP API 密钥 http_api_key_<id>）。 */
    fun isSecretPrefKey(k: String): Boolean = k in SECRET_PREF_KEYS || k.startsWith("http_api_key_")

    private val REDACT_SK = Regex("sk-[A-Za-z0-9_-]{12,}")
    private val REDACT_BEARER = Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}")
    private val REDACT_COOKIE = Regex("(?i)((?:SESSDATA|bili_jct|DedeUserID)\\s*=\\s*)[^;\\s,\"']+")
    private val REDACT_QUERY = Regex("(?i)([?&](?:key|api_?key|token|secret|access_token|auth|password|sig|signature)=)[^&\\s\"'）)]+")
    private val REDACT_HEADER_AUTH = Regex("(?i)(header:[^=\\s]+=)[^\\s,\"']+")
    private val REDACT_ENC = Regex("enc:v1:[A-Za-z0-9+/=]{12,}")

    /** 日志/错误外显前脱敏：剥离常见密钥、Bearer、B 站 Cookie 与 URL 查询凭据。 */
    fun redactSensitive(text: String): String {
        if (text.isEmpty()) return text
        return text
            .replace(REDACT_SK, "sk-***")
            .replace(REDACT_BEARER, "$1***")
            .replace(REDACT_COOKIE, "$1***")
            .replace(REDACT_QUERY, "$1***")
            .replace(REDACT_HEADER_AUTH, "$1***")
            .replace(REDACT_ENC, "enc:v1:***")
    }

    fun isEncrypted(v: String?): Boolean = v != null && v.startsWith(PREFIX)

    @Volatile
    private var cachedKey: SecretKey? = null
    private val keyLock = Any()
    private const val ERR_LOG_GAP_MS = 10L * 60L * 1000L
    @Volatile
    private var lastEncryptErrAt = 0L
    @Volatile
    private var lastDecryptErrAt = 0L

    internal interface KeyBackend {
        fun loadKey(): SecretKey?
        fun generateKey(): SecretKey
        fun deleteKey()
    }

    private val androidKeyBackend = object : KeyBackend {
        override fun loadKey(): SecretKey? {
            val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            return (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        }

        override fun generateKey(): SecretKey {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            gen.init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            return gen.generateKey()
        }

        override fun deleteKey() {
            val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            if (ks.containsAlias(ALIAS)) {
                ks.deleteEntry(ALIAS)
            }
        }
    }

    // 默认走 AndroidKeyStore；留包内替换口以便纯 JVM 自检验证失效自愈链路
    @Volatile
    internal var keyBackend: KeyBackend = androidKeyBackend

    internal fun resetCacheForTest() {
        synchronized(keyLock) {
            cachedKey = null
        }
    }

    // 仅识别密钥本身失效/不可恢复的异常；AEADBadTagException 说明密文与当前新密钥不匹配，绝不能因此删掉健康的新密钥
    private fun isKeyInvalid(e: Throwable?): Boolean {
        var cur = e
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is InvalidKeyException || cur is UnrecoverableEntryException) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun healKey(reason: Throwable): SecretKey? = synchronized(keyLock) {
        cachedKey = null
        try {
            keyBackend.deleteKey()
        } catch (e: Throwable) {
            // 部分机型损坏别名删不掉但允许覆盖写入，继续尝试重建
            Log.w(TAG, "删除失效密钥别名失败（${e.javaClass.simpleName}）")
        }
        try {
            val fresh = keyBackend.generateKey()
            cachedKey = fresh
            Log.w(TAG, "密钥库条目失效（${reason.javaClass.simpleName}），已删除旧别名并重建密钥")
            fresh
        } catch (e: Throwable) {
            Log.w(TAG, "密钥库重建失败（${e.javaClass.simpleName}）")
            null
        }
    }

    private fun key(): SecretKey {
        cachedKey?.let { return it }
        return synchronized(keyLock) {
            cachedKey?.let { return it }
            val existing = try {
                keyBackend.loadKey()
            } catch (e: Throwable) {
                if (isKeyInvalid(e)) {
                    return@synchronized healKey(e) ?: throw e
                }
                throw e
            }
            val resolved = existing ?: keyBackend.generateKey()
            cachedKey = resolved
            resolved
        }
    }

    private fun encryptWithKey(plain: String, secretKey: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val all = ByteArray(iv.size + body.size)
        System.arraycopy(iv, 0, all, 0, iv.size)
        System.arraycopy(body, 0, all, iv.size, body.size)
        return PREFIX + Base64.encodeToString(all, Base64.NO_WRAP)
    }

    private fun logEncryptErr(e: Throwable) {
        val now = System.currentTimeMillis()
        if (now - lastEncryptErrAt >= ERR_LOG_GAP_MS) {
            lastEncryptErrAt = now
            Log.w(TAG, "密钥库加密失败，拒绝降级明文（${e.javaClass.simpleName}）")
        }
    }

    /** 密钥落盘路径专用：密钥库不可用时返回 null，绝不悄悄回退成明文 */
    fun encryptOrNull(plain: String): String? {
        if (plain.isEmpty()) return ""
        if (isEncrypted(plain)) return plain
        return try {
            encryptWithKey(plain, key())
        } catch (e: Throwable) {
            if (isKeyInvalid(e)) {
                val healed = healKey(e)
                if (healed != null) {
                    try {
                        return encryptWithKey(plain, healed)
                    } catch (retryErr: Throwable) {
                        logEncryptErr(retryErr)
                        return null
                    }
                }
            }
            logEncryptErr(e)
            null
        }
    }

    /** 兼容旧调用点：失败返回空串而非明文；密钥落盘请用 [encryptOrNull] */
    fun encrypt(plain: String): String = encryptOrNull(plain).orEmpty()

    /** 解不开时返回 null，让调用方区分「本来就是空」与「密文损坏/密钥失效」 */
    fun decryptOrNull(stored: String): String? {
        if (!isEncrypted(stored)) return stored
        return try {
            val all = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            if (all.size <= IV_LEN) return null
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, all, 0, IV_LEN))
            String(cipher.doFinal(all, IV_LEN, all.size - IV_LEN), Charsets.UTF_8)
        } catch (e: Throwable) {
            if (isKeyInvalid(e)) {
                healKey(e)
            }
            val now = System.currentTimeMillis()
            if (now - lastDecryptErrAt >= ERR_LOG_GAP_MS) {
                lastDecryptErrAt = now
                Log.w(TAG, "密钥库解密失败（${e.javaClass.simpleName}）")
            }
            null
        }
    }

    fun decrypt(stored: String): String = decryptOrNull(stored).orEmpty()

    /** 读取加密偏好键的完整状态：区分「本来为空」与「已有密文但当前解不开」。 */
    data class PrefState(val plain: String, val broken: Boolean)

    /** 读一个可能加密的键并标出密文是否损坏；旧明文仅在加密成功时写回，避免密钥库异常时覆盖原值 */
    fun readPrefState(sp: SharedPreferences, k: String): PrefState {
        val raw = sp.getString(k, "").orEmpty()
        if (raw.isEmpty()) return PrefState("", false)
        if (isEncrypted(raw)) {
            val dec = decryptOrNull(raw)
            return if (dec != null) PrefState(dec, false) else PrefState("", true)
        }
        val enc = encryptOrNull(raw)
        if (enc != null) sp.edit().putString(k, enc).apply()
        return PrefState(raw, false)
    }

    /** 读一个可能加密的键；旧明文仅在加密成功时写回，避免密钥库异常时覆盖原值 */
    fun readPref(sp: SharedPreferences, k: String): String = readPrefState(sp, k).plain

    /**
     * 写一个密钥类键；加密失败或原密文当前解不开（未显式允许清空）时保留原值，
     * 绝不写明文，也不在 Keystore 偶发失败时把已有密文永久覆写成空串。
     */
    fun writePref(
        sp: SharedPreferences,
        k: String,
        v: String,
        allowClearBroken: Boolean = false,
    ) {
        val trimmed = v.trim()
        if (trimmed.isEmpty()) {
            val cur = sp.getString(k, "").orEmpty()
            if (!allowClearBroken && isEncrypted(cur) && decryptOrNull(cur) == null) {
                Log.w(TAG, "偏好键 $k 原密文暂时解不开，留空保存将保留原密文")
                return
            }
            sp.edit().putString(k, "").apply()
            return
        }
        val enc = encryptOrNull(trimmed)
        if (enc != null) {
            sp.edit().putString(k, enc).apply()
        } else {
            Log.w(TAG, "偏好键 $k 加密失败，保留原值不写明文")
        }
    }

    fun get(sp: SharedPreferences, k: String): String =
        if (isSecretPrefKey(k)) readPref(sp, k) else sp.getString(k, "").orEmpty()

    fun put(sp: SharedPreferences, k: String, v: String) {
        if (isSecretPrefKey(k)) writePref(sp, k, v)
        else sp.edit().putString(k, v.trim()).apply()
    }
}
