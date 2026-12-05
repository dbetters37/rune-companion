package com.aicontrolcenter.app.operator

import com.aicontrolcenter.core.security.SecretVault
import kotlinx.coroutines.CancellationException

/** Where the owner's Brave Search key is kept: the key vault, under [BRAVE_ALIAS], like the providers' keys. */
object WebSearchKeys {
    const val BRAVE_ALIAS = "websearch/brave"
}

/**
 * Reads the owner's Brave Search key when a search is made, for that one request's header (5 December 2026). It offers
 * no way to change or remove the key. A vault that cannot be read counts as no key: the search then uses Wikipedia.
 */
class WebSearchKeyReader(private val vault: SecretVault) {
    suspend fun isSet(): Boolean = guarded { vault.contains(WebSearchKeys.BRAVE_ALIAS) } ?: false

    suspend fun read(): String? = guarded { vault.get(WebSearchKeys.BRAVE_ALIAS) }

    private suspend fun <T> guarded(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

/** Settings › Web search: the owner saves or removes the Brave Search key. Owner-only; it never reads the key back. */
class OwnerWebSearchKey(private val vault: SecretVault) {
    suspend fun isSet(): Boolean = vault.contains(WebSearchKeys.BRAVE_ALIAS)

    suspend fun save(key: String) = vault.put(WebSearchKeys.BRAVE_ALIAS, key.trim())

    suspend fun remove() = vault.delete(WebSearchKeys.BRAVE_ALIAS)
}
