package dev.shoko.remote.shoko

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private val ED2K_DIGEST = Regex("[a-fA-F0-9]{32}")
private val ANIDB_FILE_URI = Regex("""https://anidb\.net/file/[1-9][0-9]*""")

@Serializable
internal data class ShokoVersionInfo(@SerialName("Server") val server: ShokoComponentVersion)

@Serializable
internal data class ShokoComponentVersion(@SerialName("Version") val version: String)

@Serializable
internal data class ShokoToken(@SerialName("Token") val token: String)

@Serializable
data class FilePage(
    @SerialName("Total") val total: Int = 0,
    @SerialName("List") val list: List<ShokoFile> = emptyList(),
)

@Serializable
data class ShokoFile(
    @SerialName("ID") val id: Int,
    @SerialName("Size") val size: Long = 0,
    @SerialName("Hashes") val hashes: List<FileHashDigest> = emptyList(),
    @SerialName("Locations") val locations: List<FileLocation> = emptyList(),
    @SerialName("AVDump") val avDump: FileAVDump = FileAVDump(),
    @SerialName("Release") val release: FileRelease? = null,
    @SerialName("IsIgnored") val isIgnored: Boolean = false,
) {
    val fileName: String
        get() = locations.firstOrNull()?.relativePath?.replace('\\', '/')?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() } ?: "File $id"

    val ed2kHash: String
        get() = hashes.firstOrNull { it.type.equals("ED2K", ignoreCase = true) && ED2K_DIGEST.matches(it.value) }
            ?.value.orEmpty()

    val recognized: Boolean
        get() {
            val matchedRelease = release ?: return false
            return matchedRelease.providerName.equals("AniDB", ignoreCase = true) &&
                matchedRelease.uri?.matches(ANIDB_FILE_URI) == true
        }

    val ed2kLink: String
        get() {
            val hash = ed2kHash
            if (size <= 0 || hash.isEmpty()) return ""
            val safeName = fileName.replace("|", "%7C").replace("\r", "%0D").replace("\n", "%0A")
            return "ed2k://|file|$safeName|$size|$hash|/"
        }
}

@Serializable
data class FileHashDigest(
    @SerialName("Type") val type: String,
    @SerialName("Value") val value: String,
)

@Serializable
data class FileRelease(
    @SerialName("ProviderName") val providerName: String? = null,
    @SerialName("ReleaseURI") val uri: String? = null,
)

@Serializable
data class FileLocation(
    @SerialName("RelativePath") val relativePath: String = "",
)

@Serializable
data class FileAVDump(
    @SerialName("Status") val status: String? = null,
    /** Server percentage, in the range 0..100. */
    @SerialName("Progress") val progress: Double? = null,
    @SerialName("LastDumpedAt") val lastDumpedAt: String? = null,
    @SerialName("LastVersion") val lastVersion: String? = null,
    @SerialName("StartedAt") val startedAt: String? = null,
    @SerialName("SucceededCreqCount") val succeededCreqCount: Int? = null,
    @SerialName("FailedCreqCount") val failedCreqCount: Int? = null,
    @SerialName("PendingCreqCount") val pendingCreqCount: Int? = null,
)

@Serializable
data class AnimePage(
    @SerialName("Total") val total: Int = 0,
    @SerialName("List") val list: List<Anime> = emptyList(),
)

@Serializable
data class Anime(
    @SerialName("ID") val id: Int,
    @SerialName("Title") val title: String = "",
    @SerialName("ShokoID") val shokoId: Int? = null,
    @SerialName("EpisodeCount") val episodeCount: Int? = null,
)

@Serializable
data class AVDumpStatus(
    @SerialName("Installed") val installed: Boolean = false,
    @SerialName("InstalledVersion") val installedVersion: String? = null,
    @SerialName("ExpectedVersion") val expectedVersion: String? = null,
)

@Serializable
data class AVDumpEvent(
    @SerialName("Type") val type: String,
    @SerialName("SessionID") val sessionId: Int? = null,
    @SerialName("VideoIDs") val videoIds: List<Int> = emptyList(),
    /** Server percentage, in the range 0..100. */
    @SerialName("Progress") val progress: Double? = null,
    @SerialName("ed2ks") val ed2ks: List<String> = emptyList(),
    @SerialName("SucceededCreqCount") val succeededCreqCount: Int? = null,
    @SerialName("FailedCreqCount") val failedCreqCount: Int? = null,
    @SerialName("PendingCreqCount") val pendingCreqCount: Int? = null,
    @SerialName("Message") val message: String? = null,
    @SerialName("ErrorMessage") val errorMessage: String? = null,
    @SerialName("StartedAt") val startedAt: String? = null,
    @SerialName("EndedAt") val endedAt: String? = null,
) {
    val isTerminal: Boolean get() = type in terminalTypes
    val failed: Boolean get() = isTerminal && type != "Success"

    companion object {
        val terminalTypes = setOf(
            "Success", "Failure", "Error", "MissingApiKey", "InvalidCredentials", "Timeout",
            "GenericException", "InstallException",
        )
    }
}

class ShokoException(
    val statusCode: Int,
    message: String,
    val outcomeUnknown: Boolean = false,
) : Exception(message)
