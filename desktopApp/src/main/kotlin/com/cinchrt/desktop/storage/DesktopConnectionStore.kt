package com.cinchrt.desktop.storage

import com.cinchrt.app.chat.ProtectedConnectionStore

internal class DesktopConnectionStore(private val vault: DesktopEncryptedSecretVault) : ProtectedConnectionStore {
    private val namespace = "chat_api"

    override fun read(): String? {
        val value = vault.getSecret(namespace, "connection")
        check(value != null || !vault.namespaceFile(namespace).exists())
        return value
    }

    override fun write(encoded: String?) {
        if (encoded == null) vault.clearNamespace(namespace)
        else vault.saveSecret(namespace, "connection", encoded)
        check(read() == encoded)
    }
}
