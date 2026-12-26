package com.cinchrt.app.chat

import android.content.Context
import com.cinchrt.app.models.AesGcmKeyProvider
import com.cinchrt.app.models.AndroidKeyStoreKeyProvider
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

internal class AndroidConnectionStore(
    context: Context,
    private val keys: AesGcmKeyProvider = AndroidKeyStoreKeyProvider(),
) : ProtectedConnectionStore {
    private val alias = "cinchrt_chat_api"
    private val prefs = context.getSharedPreferences(alias, Context.MODE_PRIVATE)

    override fun read(): String? {
        val saved = prefs.getString("connection", null) ?: return null
        val blob = Base64.getDecoder().decode(saved)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(keys.getKeyOrNull(alias)), GCMParameterSpec(128, blob, 0, 12))
        return cipher.doFinal(blob, 12, blob.size - 12).decodeToString()
    }

    override fun write(encoded: String?) {
        if (encoded == null) {
            check(prefs.edit().clear().commit())
            keys.deleteKey(alias)
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keys.getOrCreateKey(alias))
        check(cipher.iv.size == 12)
        val blob = cipher.iv + cipher.doFinal(encoded.encodeToByteArray())
        check(prefs.edit().putString("connection", Base64.getEncoder().encodeToString(blob)).commit())
    }
}
