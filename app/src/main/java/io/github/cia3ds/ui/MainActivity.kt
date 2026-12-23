package io.github.cia3ds.ui

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import io.github.cia3ds.R
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val KEY_INCOMING_URIS = "incomingUris"
private const val KEY_INCOMING_IS_BUNDLE = "incomingIsBundle"
private const val KEY_INCOMING_GRANT_HELD = "incomingGrantHeld"
private const val KEY_RESTORED_DECRYPT_GENERATION = "restoredDecryptGeneration"
private const val KEY_RESTORED_PACK_GENERATION = "restoredPackGeneration"

class MainActivity : ComponentActivity() {

    private var queuedIncomingState: QueuedIncomingState? = null
    private var heldRestoredDeliveries: List<IncomingFile> = emptyList()
    private var restoredDecryptGeneration: Int? = null
    private var restoredPackGeneration: Int? = null
    companion object {
        private val heldPersistableGrants = mutableMapOf<Uri, Int>()

        private fun releasePersistableShare(
            resolver: ContentResolver,
            uri: Uri,
            grantHeld: Boolean,
        ) {
            if (!grantHeld) return
            val count = heldPersistableGrants[uri] ?: return
            if (count > 1) {
                heldPersistableGrants[uri] = count - 1
                return
            }
            heldPersistableGrants.remove(uri)
            runCatching {
                resolver.releasePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }

        private var persistedGrantsReconciled = false

        private fun reconcilePersistedGrants(resolver: ContentResolver) {
            if (persistedGrantsReconciled) return
            val persisted = runCatching { resolver.persistedUriPermissions }
                .getOrNull() ?: return
            persistedGrantsReconciled = true
            for (permission in persisted) {
                if (permission.isReadPermission &&
                    permission.uri !in heldPersistableGrants
                ) {
                    runCatching {
                        resolver.releasePersistableUriPermission(
                            permission.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val restoredDeliveries = savedInstanceState?.let { state ->
            restoredDeliveries(state)
        }.orEmpty()
        val initial = if (savedInstanceState == null) extractUri(intent) else null
        val hasRestored = restoredDeliveries.isNotEmpty()
        val incoming = QueuedIncomingState(
            if (hasRestored) null else initial?.let { stampedDelivery(it) },
        )
        queuedIncomingState = incoming
        if (hasRestored) {
            val inheritedShares = heldPersistableGrants.toMap()
            val adoptedShares = mutableMapOf<Uri, Int>()
            heldRestoredDeliveries = restoredDeliveries.map { delivery ->
                val adopted = delivery.grantHeld &&
                    (adoptedShares[delivery.uri] ?: 0) <
                    (inheritedShares[delivery.uri] ?: 0)
                if (adopted) {
                    adoptedShares[delivery.uri] =
                        (adoptedShares[delivery.uri] ?: 0) + 1
                }
                val taken = adopted || takePersistableIfOffered(delivery.uri)
                IncomingFile(
                    delivery.uri,
                    delivery.isBundle,
                    grantHeld = taken,
                    releaseGrant = grantReleaseCallback(delivery.uri, taken),
                )
            }
            restoredDecryptGeneration = savedInstanceState
                ?.getInt(KEY_RESTORED_DECRYPT_GENERATION, -1)
                ?.takeIf { it >= 0 }
            restoredPackGeneration = savedInstanceState
                ?.getInt(KEY_RESTORED_PACK_GENERATION, -1)
                ?.takeIf { it >= 0 }
            revalidateRestoredDeliveries(heldRestoredDeliveries)
        }
        reconcilePersistedGrants(contentResolver)
        setContent {
            Cia3dsApp(incoming)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val live = listOfNotNull(
            queuedIncomingState?.value,
            queuedIncomingState?.queued,
        ) + heldRestoredDeliveries
        if (live.isNotEmpty()) {
            outState.putStringArray(
                KEY_INCOMING_URIS,
                live.map { it.uri.toString() }.toTypedArray(),
            )
            outState.putIntArray(
                KEY_INCOMING_IS_BUNDLE,
                live.map {
                    when (it.isBundle) {
                        true -> 1
                        false -> 0
                        null -> -1
                    }
                }.toIntArray(),
            )
            outState.putIntArray(
                KEY_INCOMING_GRANT_HELD,
                live.map { if (it.grantHeld) 1 else 0 }.toIntArray(),
            )
            if (heldRestoredDeliveries.isNotEmpty()) {
                restoredDecryptGeneration?.let {
                    outState.putInt(KEY_RESTORED_DECRYPT_GENERATION, it)
                }
                restoredPackGeneration?.let {
                    outState.putInt(KEY_RESTORED_PACK_GENERATION, it)
                }
            }
        }
    }

    private fun restoredDeliveries(state: Bundle): List<IncomingFile> {
        val uris = state.getStringArray(KEY_INCOMING_URIS) ?: return emptyList()
        val bundles = state.getIntArray(KEY_INCOMING_IS_BUNDLE)
        val grantsHeld = state.getIntArray(KEY_INCOMING_GRANT_HELD)
        return uris.mapIndexed { index, uri ->
            IncomingFile(
                Uri.parse(uri),
                when (bundles?.getOrNull(index)) {
                    1 -> true
                    0 -> false
                    else -> null
                },
                grantHeld = grantsHeld?.getOrNull(index) == 1,
            )
        }
    }

    private fun takePersistableIfOffered(uri: Uri): Boolean {
        val taken = runCatching {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }.isSuccess
        if (taken) {
            heldPersistableGrants[uri] = (heldPersistableGrants[uri] ?: 0) + 1
        }
        return taken
    }

    private fun stampedDelivery(uri: Uri): IncomingFile {
        val taken = takePersistableIfOffered(uri)
        return IncomingFile(
            uri,
            grantHeld = taken,
            releaseGrant = grantReleaseCallback(uri, taken),
        )
    }

    private fun grantReleaseCallback(uri: Uri, grantHeld: Boolean): () -> Unit {
        val resolver = applicationContext.contentResolver
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                releasePersistableShare(resolver, uri, grantHeld)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            val pending = listOfNotNull(
                queuedIncomingState?.value,
                queuedIncomingState?.queued,
            ) + heldRestoredDeliveries
            pending.forEach { it.releaseGrant() }
        }
    }

    private fun revalidateRestoredDeliveries(
        restored: List<IncomingFile>,
    ) {
        val candidates = restored.map { it.uri }.distinct()
        if (candidates.isEmpty()) return
        val decryptState = ViewModelProvider(this)[DecryptUiState::class.java]
        val packState = ViewModelProvider(this)[PackUiState::class.java]
        val decryptGeneration = restoredDecryptGeneration
            ?.takeIf { it <= decryptState.inputChangeGeneration }
            ?: decryptState.inputChangeGeneration
        val packGeneration = restoredPackGeneration
            ?.takeIf { it <= packState.selectionGeneration }
            ?: packState.selectionGeneration
        restoredDecryptGeneration = decryptGeneration
        restoredPackGeneration = packGeneration
        lifecycleScope.launch {
            val dead = withContext(Dispatchers.IO) {
                candidates.filter { uri ->
                    runCatching {
                        contentResolver.openFileDescriptor(uri, "r").use { }
                    }.isFailure
                }
            }
            heldRestoredDeliveries = emptyList()
            val superseded = decryptState.inputChangeGeneration != decryptGeneration ||
                decryptState.singleAccepting || decryptState.additionalAccepting ||
                packState.selectionGeneration != packGeneration ||
                packState.anyLoading
            queuedIncomingState?.let { state ->
                for (survivor in restored) {
                    if (survivor.uri in dead) {
                        survivor.releaseGrant()
                        continue
                    }
                    if (superseded) {
                        survivor.releaseGrant()
                        continue
                    }
                    when {
                        state.value == null -> state.value = survivor
                        state.queued == null -> state.queued = survivor
                        else -> survivor.releaseGrant()
                    }
                }
            }
            if (dead.isEmpty()) return@launch
            Toast.makeText(
                this@MainActivity, R.string.incoming_open_failed, Toast.LENGTH_LONG,
            ).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractUri(intent)?.let { uri ->
            val state = queuedIncomingState ?: return@let
            val delivery = stampedDelivery(uri)
            if (state.value == null) {
                state.value = delivery
            } else {
                state.queued?.releaseGrant()
                state.queued = delivery
            }
        }
    }

    private fun extractUri(intent: Intent?): Uri? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
    }
}
