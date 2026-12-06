package io.github.alejandro12120.vela.keys

import android.app.Application
import android.hardware.biometrics.BiometricManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.alejandro12120.vela.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class KeysViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = KeystoreKeys(application)
    var keys by mutableStateOf<List<SshKey>>(emptyList())
        private set
    var loading by mutableStateOf(true)
        private set
    var loadFailed by mutableStateOf(false)
        private set
    var working by mutableStateOf(false)
        private set
    var createdKeyId by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    var creationError by mutableStateOf<Int?>(null)
        private set
    var publicKeys by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var failedExports by mutableStateOf<Set<String>>(emptySet())
        private set

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            loading = true
            loadFailed = false
            try {
                keys = repository.list()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                loadFailed = true
            } finally {
                loading = false
            }
        }
    }

    fun generate(name: String, requireBiometric: Boolean) {
        if (working) return
        creationError = null
        if (requireBiometric && getApplication<Application>()
                .getSystemService(BiometricManager::class.java)
                ?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) != BiometricManager.BIOMETRIC_SUCCESS) {
            creationError = R.string.biometric_unavailable
            return
        }
        working = true
        viewModelScope.launch {
            try {
                val key = repository.generate(name, requireBiometric)
                keys = repository.list()
                createdKeyId = key.id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: DuplicateKeyNameException) {
                creationError = R.string.key_name_duplicate
            } catch (_: Exception) {
                creationError = R.string.key_create_failed
            } finally {
                working = false
            }
        }
    }

    fun loadPublicKey(id: String) {
        if (id in publicKeys) return
        failedExports = failedExports - id
        viewModelScope.launch {
            try {
                val publicKey = repository.publicKeyOpenSsh(id)
                publicKeys = publicKeys + (id to publicKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failedExports = failedExports + id
                error = R.string.key_export_failed
            }
        }
    }

    fun delete(id: String) {
        if (working) return
        working = true
        viewModelScope.launch {
            try {
                repository.delete(id)
                publicKeys = publicKeys - id
                keys = repository.list()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = R.string.key_delete_failed
                refresh()
            } finally {
                working = false
            }
        }
    }

    fun dismissCreationError() { creationError = null }
    fun acknowledgeCreation() { createdKeyId = null }
    fun dismissError() { error = null }
}
