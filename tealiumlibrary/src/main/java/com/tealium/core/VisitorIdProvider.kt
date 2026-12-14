package com.tealium.core

import com.tealium.core.persistence.DataLayer
import com.tealium.core.persistence.Expiry
import com.tealium.core.persistence.VisitorStorage
import com.tealium.core.persistence.sha256
import com.tealium.dispatcher.Dispatch
import com.tealium.tealiumlibrary.BuildConfig
import java.util.*

internal class VisitorIdProvider(
    private val existingVisitorId: String?,
    private val visitorIdKey: String?,
    private val visitorStorage: VisitorStorage,
    private val dataLayer: DataLayer,
    private val onVisitorIdUpdated: (String) -> Unit,
) : DataLayer.DataLayerUpdatedListener {

    constructor(
        config: TealiumConfig,
        visitorStorage: VisitorStorage,
        dataLayer: DataLayer,
        onVisitorIdUpdated: (String) -> Unit
    ) : this(
        config.existingVisitorId,
        config.visitorIdentityKey,
        visitorStorage,
        dataLayer,
        onVisitorIdUpdated
    )

    var currentVisitorId: String = getOrCreateVisitorId()
        private set(value) {
            if (field != value) {
                field = value
                visitorStorage.currentVisitorId = value
                visitorStorage.currentIdentity?.let { currentIdentity ->
                    visitorStorage.saveVisitorId(currentIdentity, currentVisitorId)
                }
                putInDataLayer(value)
                onVisitorIdUpdated(value)
            }
        }

    init {
        // One-time reconciliation with the DataLayer's "tealium_visitor_id". Legacy migrations on
        // 1.5.0 through 1.9.x ran after this provider was created, so [visitorStorage] holds a
        // generated id while the DataLayer holds the legacy id that events were attributed to.
        // Adopt the DataLayer value once; afterward the stored id is authoritative. Runs before
        // [retrieveIdentityFromDataLayer] so a stored identity is relinked to the reconciled id
        // and a genuine identity change still resets the visitor id.
        val dataLayerVisitorId = dataLayer.getString(Dispatch.Keys.TEALIUM_VISITOR_ID)
        val isReconciled = visitorStorage.isVisitorIdReconciled
        when {
            dataLayerVisitorId.isNullOrEmpty() -> putInDataLayer(currentVisitorId)
            !isReconciled && dataLayerVisitorId != currentVisitorId -> {
                Logger.dev(
                    BuildConfig.TAG,
                    "Visitor id in DataLayer ($dataLayerVisitorId) differs from stored visitor " +
                            "id ($currentVisitorId); using DataLayer value."
                )
                currentVisitorId = dataLayerVisitorId
            }
        }
        if (!isReconciled) {
            visitorStorage.isVisitorIdReconciled = true
        }

        retrieveIdentityFromDataLayer()
    }

    fun resetVisitorId(): String {
        Logger.dev(BuildConfig.TAG, "Resetting current visitor id")

        val newId = generateVisitorId()
        currentVisitorId = newId
        return newId
    }

    fun clearStoredVisitorIds() {
        Logger.dev(BuildConfig.TAG, "Clearing stored visitor ids")
        visitorStorage.clear()
        resetVisitorId()
        // the new id has just been written to both storage and the DataLayer; clear() wiped the
        // flag, so restore it or a later DataLayer edit would be adopted on the next launch
        visitorStorage.isVisitorIdReconciled = true

        // required to stop stitching issues
        retrieveIdentityFromDataLayer()
    }

    override fun onDataUpdated(key: String, value: Any) {
        if (key == visitorIdKey) {
            (value as? String)?.let { newIdentity ->
                if (newIdentity.isNotBlank()) {
                    changeIdentity(newIdentity)
                }
            }
        }
    }

    private fun changeIdentity(newIdentity: String) {

        // Set current identity
        val oldIdentity = visitorStorage.currentIdentity
        val hashedNewIdentity = newIdentity.sha256()

        if (hashedNewIdentity != oldIdentity) {
            Logger.dev(BuildConfig.TAG, "Identity change has been detected.")
            visitorStorage.currentIdentity = hashedNewIdentity
        }

        // check for known matching visitor id
        val knownVisitorId = visitorStorage.getVisitorId(hashedNewIdentity)
        if (knownVisitorId != null) {
            if (knownVisitorId != currentVisitorId) {
                Logger.dev(
                    BuildConfig.TAG,
                    "Identity has been seen before; setting known visitor id"
                )
                // visitor is known - update current visitor id
                currentVisitorId = knownVisitorId
            }
        } else if (oldIdentity == null) {
            Logger.dev(BuildConfig.TAG, "Identity unknown; linking to current visitor id")
            // no identity yet - link with current anonymous id
            visitorStorage.saveVisitorId(hashedNewIdentity, currentVisitorId)
        } else {
            Logger.dev(BuildConfig.TAG, "Identity unknown; resetting visitor id")
            // we have updated identity - need to update linked visitor id
            resetVisitorId()
        }
    }

    override fun onDataRemoved(keys: Set<String>) {
        // nothing to do
    }

    private fun retrieveIdentityFromDataLayer() {
        visitorIdKey?.let { idKey ->
            dataLayer.getString(idKey)?.let { dataLayerIdentity ->
                onDataUpdated(idKey, dataLayerIdentity)
            }
        }
    }

    private fun getOrCreateVisitorId(): String {
        return visitorStorage.currentVisitorId
            ?: (dataLayer.getString(Dispatch.Keys.TEALIUM_VISITOR_ID)
                ?.takeIf { it.isNotEmpty() }                            // previously saved visitor id
                ?: existingVisitorId                                    // known existing Id
                ?: generateVisitorId()).also {
                // notify of new visitor id
                currentVisitorId = it
            }
    }

    private fun putInDataLayer(visitorId: String) {
        // compatibility
        dataLayer.putString(Dispatch.Keys.TEALIUM_VISITOR_ID, visitorId, Expiry.FOREVER)
    }

    companion object {
        private fun generateVisitorId(uuid: UUID = UUID.randomUUID()): String {
            return uuid.toString().replace("-", "")
        }
    }
}
