package com.ormo.manager.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.gson.Gson
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val PREFERENCES = "session"
private const val ENTRY = "data"
private const val KEY_STORE = "AndroidKeyStore"
private const val KEY_ALIAS = "ormo_session"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val IV_LENGTH = 12
private const val TAG_BITS = 128

/**
 * 토큰을 Android Keystore의 키로 암호화해 앱 전용 저장소에 둔다.
 * 읽을 수 없으면(키가 사라짐 · 손상) 지우고 다시 로그인하게 한다.
 */
class KeystoreSessionStore(context: Context) : SessionStore {

    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val gson = Gson()

    /** 저장 형식. 어느 값이든 빠졌으면 버린다. */
    private data class Saved(
        val accessToken: String?,
        val refreshToken: String?,
        val staffName: String?,
        val storeId: Long?,
        val storeName: String?,
        val role: String?,
    )

    override fun load(): StaffSession? {
        val stored = preferences.getString(ENTRY, null) ?: return null
        val session = runCatching {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_LENGTH))
            val json = String(cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH), Charsets.UTF_8)
            val saved = gson.fromJson(json, Saved::class.java)
            StaffSession(
                accessToken = saved.accessToken!!,
                refreshToken = saved.refreshToken!!,
                staffName = saved.staffName!!,
                storeId = saved.storeId!!,
                storeName = saved.storeName!!,
                role = saved.role,
            )
        }.getOrNull()
        if (session == null) clear()
        return session
    }

    override fun save(session: StaffSession) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.iv + cipher.doFinal(gson.toJson(session).toByteArray(Charsets.UTF_8))
        // 갱신 토큰은 한 번 쓰면 바뀌므로 바로 디스크에 남긴다.
        preferences.edit().putString(ENTRY, Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit()
    }

    override fun clear() {
        preferences.edit().remove(ENTRY).commit()
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEY_STORE).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEY_STORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}
