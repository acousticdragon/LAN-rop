package com.landrop.app.network

import android.content.Context

enum class TrustPolicy {
    ASK,
    TRUSTED,
    BLOCKED
}

enum class SaveFolderOption(val label: String, val subPath: String) {
    DOWNLOADS("Descargas", "LanDrop"),
    DOCUMENTS("Documentos", "LanDrop"),
    PICTURES("Imágenes", "LanDrop")
}

data class PendingTransferRequest(
    val requestId: String,
    val senderIp: String,
    val deviceName: String,
    val fileName: String,
    val fileSizeBytes: Long
)

data class PendingBrowseRequest(
    val requestId: String,
    val senderIp: String,
    val deviceName: String
)

data class RemoteFileEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val sizeBytes: Long
)

data class RemoteBrowseListing(
    val currentPath: String,
    val parentPath: String?,
    val roots: List<RemoteFileEntry>,
    val entries: List<RemoteFileEntry>
)

class DeviceTrustManager(context: Context) {
    private val prefs = context.getSharedPreferences("landrop_trust_prefs", Context.MODE_PRIVATE)

    fun getPolicy(deviceKey: String): TrustPolicy {
        val raw = prefs.getString("policy_$deviceKey", TrustPolicy.ASK.name)
        return runCatching { TrustPolicy.valueOf(raw ?: TrustPolicy.ASK.name) }
            .getOrDefault(TrustPolicy.ASK)
    }

    fun setPolicy(deviceKey: String, policy: TrustPolicy) {
        prefs.edit().putString("policy_$deviceKey", policy.name).apply()
    }

    fun getPreferredFolder(deviceKey: String): SaveFolderOption {
        val raw = prefs.getString("folder_$deviceKey", SaveFolderOption.DOWNLOADS.name)
        return runCatching { SaveFolderOption.valueOf(raw ?: SaveFolderOption.DOWNLOADS.name) }
            .getOrDefault(SaveFolderOption.DOWNLOADS)
    }

    fun setPreferredFolder(deviceKey: String, folder: SaveFolderOption) {
        prefs.edit().putString("folder_$deviceKey", folder.name).apply()
    }

    fun clearAllPolicies() {
        prefs.edit().clear().apply()
    }
}
