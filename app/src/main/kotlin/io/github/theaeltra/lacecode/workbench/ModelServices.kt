package io.github.theaeltra.lacecode.workbench

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.agent.ModelService
import io.github.theaeltra.lacecode.agent.secretOf
import io.github.theaeltra.lacecode.agent.servicesOf
import io.github.theaeltra.lacecode.agent.storedOf
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/** Encrypts what must not be readable in a copy of the app's files. */
internal interface Seal {
    fun close(content: ByteArray): ByteArray

    /** Throws [GeneralSecurityException] when the content was not closed with the same key. */
    fun open(sealed: ByteArray): ByteArray
}

/** The key never leaves Android's key store. */
internal class KeystoreSeal : Seal {
    override fun close(content: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return cipher.iv + cipher.doFinal(content)
    }

    override fun open(sealed: ByteArray): ByteArray {
        if (sealed.size < IV_SIZE) throw GeneralSecurityException("too short")
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_SIZE))
        return cipher.doFinal(sealed, IV_SIZE, sealed.size - IV_SIZE)
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val STORE = "AndroidKeyStore"
        const val ALIAS = "model-services"
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_BITS = 128
    }
}

/**
 * The services of the built-in agent, with the user's keys.
 *
 * Only for the main thread.
 */
internal class ModelServices(
    scope: CoroutineScope,
    private val disk: CoroutineContext,
    private val file: File,
    private val seal: Seal,
    private val onChanged: () -> Unit,
) {
    var all by mutableStateOf(emptyList<ModelService>())
        private set

    /** Before that, an empty list says nothing. */
    var isLoaded by mutableStateOf(false)
        private set

    /** Android lost the key of the file, so the user has to enter his keys again. */
    var isDamaged by mutableStateOf(false)
        private set

    private val loading = scope.launch {
        val stored: List<ModelService>? = withContext(disk) {
            if (!file.exists()) return@withContext emptyList()
            guarded { servicesOf(JSONObject(String(seal.open(file.readBytes())))) }
        }
        isDamaged = stored == null
        all = stored.orEmpty()
        isLoaded = true
    }

    /** Waits until the stored services are known. */
    suspend fun load() = loading.join()

    /** What the agent signs in with. Null when there is nothing. */
    suspend fun secret(): JSONObject? {
        load()
        return if (all.isEmpty()) null else secretOf(all)
    }

    /** False when it could not be stored. Nothing changes in that case. A quiet change is not reported. */
    suspend fun save(service: ModelService, isQuiet: Boolean = false): Boolean {
        load()
        val isKnown = all.any { it.id == service.id }
        return store(if (isKnown) all.map { if (it.id == service.id) service else it } else all + service, isQuiet)
    }

    suspend fun remove(id: String): Boolean {
        load()
        return store(all.filter { it.id != id })
    }

    private suspend fun store(services: List<ModelService>, isQuiet: Boolean = false): Boolean {
        val isStored = withContext(disk) {
            guarded<Unit> {
                if (services.isEmpty()) {
                    if (file.exists() && !file.delete()) throw IOException("cannot delete ${file.name}")
                } else {
                    replace(file, seal.close(storedOf(services).toString().toByteArray()))
                }
            }
        } != null
        if (isStored) {
            all = services
            isDamaged = false
            if (!isQuiet) onChanged()
        }
        return isStored
    }

    private fun <T : Any> guarded(work: () -> T): T? = try {
        work()
    } catch (_: IOException) {
        null
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) {
        null
    } catch (_: JSONException) {
        null
    }
}
