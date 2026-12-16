package com.edde746.plezy.desktop.secrets

import com.edde746.plezy.desktop.desktopLog
import com.edde746.plezy.secrets.SecretStore
import dev.edde746.desktop.secrets.LibsecretStore
import dev.edde746.desktop.secrets.LinuxSecretStore
import dev.edde746.desktop.secrets.SecretServiceUnavailableException
import dev.edde746.desktop.secrets.WindowsCredentialStore
import java.nio.file.Path
import dev.edde746.desktop.secrets.SecretStore as KitSecretStore

/**
 * The [SecretStore] of the OS the app runs on (kmp-kit's desktop-platform): Windows Credential Manager or, on Linux,
 * the freedesktop Secret Service through libsecret with [SECRETS_FILE] in [directory] (the app's data folder) where the
 * session has none. Nothing native is loaded until the first call. The names the secrets are stored under are Plezy's
 * own, as earlier versions stored them.
 */
internal fun desktopSecretStore(directory: Path): SecretStore {
    val os = System.getProperty("os.name")
    val store = when {
        os.startsWith("Windows") -> WindowsCredentialStore(TARGET_PREFIX, PART_KEYWORD)
        // steamos fork: the file in both sessions (see FileFirstSecrets).
        os.startsWith("Linux") -> return FileFirstSecrets(
            KitSecrets(LinuxSecretStore(NoSecretService, directory.resolve(SECRETS_FILE), desktopLog)),
            KitSecrets(LibsecretStore(SCHEMA) { "Plezy: $it" }),
        )
        else -> throw UnsupportedOperationException("No secret store for $os: the desktop app supports Windows and Linux")
    }
    return KitSecrets(store)
}

/**
 * steamos fork: Steam's Game Mode session has no Secret Service (the KDE wallet only opens in the Plasma session), so
 * kmp-kit kept its secrets in [SECRETS_FILE] there, and the next desktop run moved them into the wallet and deleted the
 * file: every switch to Game Mode asked to sign in again. The secrets now stay in the file (readable by this user
 * alone) in both sessions; ones still in the wallet move to the file the first time they are read in a session that
 * has it.
 */
private class FileFirstSecrets(private val file: SecretStore, private val keyring: SecretStore) : SecretStore {
    override suspend fun get(key: String): ByteArray? {
        file.get(key)?.let { return it }
        val moved = runCatching { keyring.get(key) }.getOrNull() ?: return null
        file.put(key, moved)
        return moved
    }

    override suspend fun put(key: String, value: ByteArray) = file.put(key, value)

    override suspend fun delete(key: String) {
        file.delete(key)
        runCatching { keyring.delete(key) }
    }

    override suspend fun deleteAll(prefix: String) {
        file.deleteAll(prefix)
        runCatching { keyring.deleteAll(prefix) }
    }

    override val unprotectedFile: String? get() = file.unprotectedFile
}

/** A Secret Service that is never there, so kmp-kit's Linux store keeps everything in its file. */
private object NoSecretService : KitSecretStore {
    private fun absent(): Nothing = throw SecretServiceUnavailableException("steamos fork: secrets stay in $SECRETS_FILE", null)

    override suspend fun get(key: String): ByteArray? = absent()

    override suspend fun put(key: String, value: ByteArray) {
        absent()
    }

    override suspend fun delete(key: String) {
        absent()
    }

    override suspend fun deleteAll(prefix: String) {
        absent()
    }
}

/** kmp-kit's store as Plezy's [SecretStore]. */
private class KitSecrets(private val store: KitSecretStore) : SecretStore {
    override suspend fun get(key: String): ByteArray? = store.get(key)

    override suspend fun put(key: String, value: ByteArray) = store.put(key, value)

    override suspend fun delete(key: String) = store.delete(key)

    override suspend fun deleteAll(prefix: String) = store.deleteAll(prefix)

    override val unprotectedFile: String? get() = store.unprotectedFile?.toString()
}

/** The Linux secrets' file without a Secret Service, in the app's data folder. */
internal const val SECRETS_FILE = "secrets.properties"

/** Credential Manager's target names: this prefix, then the key. */
private const val TARGET_PREFIX = "com.edde746.plezy/"

/** The attribute keyword of a secret's parts past Credential Manager's blob limit: this, then the part's number. */
private const val PART_KEYWORD = "Plezy_Part"

/** libsecret's schema name, whose attribute `key` holds the key. */
private const val SCHEMA = "com.edde746.plezy.Secret"
