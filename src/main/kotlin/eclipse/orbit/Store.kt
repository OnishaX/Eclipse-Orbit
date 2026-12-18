package eclipse.orbit

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

@Serializable
data class Admin(val username: String, val passwordHash: String, val salt: String)

@Serializable
data class Profile(val id: String, val name: String, val createdAt: Long)

@Serializable
data class ProfileVault(
    val profileId: String,
    val revision: Long,
    val salt: String,
    val nonce: String,
    val ciphertext: String,
)

@Serializable
data class PassphraseVerifier(val salt: String, val nonce: String, val ciphertext: String)

sealed interface SavePassphraseVerifierResult {
    data class Saved(val verifier: PassphraseVerifier) : SavePassphraseVerifierResult
    data class Existing(val verifier: PassphraseVerifier) : SavePassphraseVerifierResult
    data object ExistingVaults : SavePassphraseVerifierResult
    data object UnknownDevice : SavePassphraseVerifierResult
}

@Serializable
data class AssignedProfile(val profile: Profile, val vault: ProfileVault?)

sealed interface SaveProfileVaultResult {
    data class Saved(val vault: ProfileVault) : SaveProfileVaultResult
    data object NotAssigned : SaveProfileVaultResult
    data object Conflict : SaveProfileVaultResult
}

@Serializable
data class Device(
    val id: String,
    val name: String,
    val model: String,
    val tokenHash: String,
    val pairedAt: Long,
    val lastSeen: Long,
    val profileIds: List<String> = emptyList(),
)

@Serializable
data class IssueResolution(val action: String, val requestedAt: Long)

/** A short, content-free sync problem reported by a TV. Never carries profile settings. */
@Serializable
data class SyncIssue(
    val id: String,
    val deviceId: String,
    val profileId: String? = null,
    val userName: String? = null,
    val code: String,
    val message: String,
    val firstSeen: Long,
    val lastSeen: Long,
    val status: String = "open",
    val resolution: IssueResolution? = null,
)

sealed interface ResolveIssueResult {
    data object Requested : ResolveIssueResult
    data object NotFound : ResolveIssueResult
    data object NotResolvable : ResolveIssueResult
}

val RESOLVABLE_ISSUE_CODES = setOf("conflict", "needs-setup")
const val MAX_ISSUES_PER_DEVICE = 200

@Serializable
data class State(
    val serverId: String = UUID.randomUUID().toString(),
    val admins: List<Admin> = emptyList(),
    val profiles: List<Profile> = emptyList(),
    val devices: List<Device> = emptyList(),
    val profileVaults: List<ProfileVault> = emptyList(),
    val passphraseVerifier: PassphraseVerifier? = null,
    val issues: List<SyncIssue> = emptyList(),
)

/** JSON-file persistence under the data volume. All mutations are serialised through [lock]. */
class Store(private val dataDir: Path) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
    private val stateFile = dataDir.resolve("state.json")
    private val backupsDir = dataDir.resolve("backups")
    private val lock = Any()
    @Volatile private var state: State

    init {
        Files.createDirectories(backupsDir)
        state = if (Files.exists(stateFile)) json.decodeFromString(Files.readString(stateFile)) else State()
        save()
    }

    val serverId: String get() = state.serverId
    val hasAdmin: Boolean get() = state.admins.isNotEmpty()

    fun devices(): List<Device> = state.devices
    fun profiles(): List<Profile> = state.profiles
    fun issues(): List<SyncIssue> = state.issues

    fun bootstrapAdmin(username: String, password: String?) = synchronized(lock) {
        if (state.admins.none { it.username == username } && password != null) {
            update { it.copy(admins = it.admins + newAdmin(username, password)) }
        }
    }

    fun createFirstAdmin(username: String, password: String): Boolean = synchronized(lock) {
        if (hasAdmin) return false
        update { it.copy(admins = listOf(newAdmin(username, password))) }
        true
    }

    fun checkAdmin(username: String, password: String): Boolean {
        val admin = state.admins.firstOrNull { it.username == username } ?: return false
        return MessageDigest.isEqual(
            hashPassword(password, Base64.getDecoder().decode(admin.salt)).toByteArray(),
            admin.passwordHash.toByteArray(),
        )
    }

    fun addProfile(name: String): Profile = synchronized(lock) {
        val profile = Profile(UUID.randomUUID().toString(), name, System.currentTimeMillis())
        update { it.copy(profiles = it.profiles + profile) }
        profile
    }

    fun createDeviceProfile(deviceId: String, id: String, name: String): Profile? = synchronized(lock) {
        val device = state.devices.firstOrNull { it.id == deviceId } ?: return null
        val existing = state.profiles.firstOrNull { it.id == id }
        if (existing != null) {
            require(id in device.profileIds) { "User ID already exists" }
            return existing
        }
        val profile = Profile(id, name, System.currentTimeMillis())
        update { s -> s.copy(profiles = s.profiles + profile,
            devices = s.devices.map { if (it.id == deviceId) it.copy(profileIds = it.profileIds + id) else it }) }
        profile
    }

    fun removeProfile(id: String) = synchronized(lock) {
        update { s ->
            s.copy(profiles = s.profiles.filterNot { it.id == id },
                devices = s.devices.map { d -> d.copy(profileIds = d.profileIds - id) },
                profileVaults = s.profileVaults.filterNot { it.profileId == id })
        }
    }

    fun assignedProfileVaults(deviceId: String): List<ProfileVault>? = synchronized(lock) {
        val device = state.devices.firstOrNull { it.id == deviceId } ?: return null
        state.profileVaults.filter { it.profileId in device.profileIds }
    }

    fun assignedProfiles(deviceId: String): List<AssignedProfile>? = synchronized(lock) {
        val device = state.devices.firstOrNull { it.id == deviceId } ?: return null
        state.profiles.filter { it.id in device.profileIds }.map { profile ->
            AssignedProfile(profile, state.profileVaults.firstOrNull { it.profileId == profile.id })
        }
    }

    /** Explicit TV-side opt-in; pairing alone never expands user assignments. */
    fun assignAllProfiles(deviceId: String): List<AssignedProfile>? = synchronized(lock) {
        if (state.devices.none { it.id == deviceId }) return null
        val ids = state.profiles.map { it.id }
        update { s -> s.copy(devices = s.devices.map {
            if (it.id == deviceId) it.copy(profileIds = ids) else it
        }) }
        assignedProfiles(deviceId)
    }

    fun passphraseVerifier(deviceId: String): Pair<Boolean, PassphraseVerifier?> = synchronized(lock) {
        if (state.devices.none { it.id == deviceId }) return false to null
        true to state.passphraseVerifier
    }

    fun savePassphraseVerifier(deviceId: String, verifier: PassphraseVerifier): SavePassphraseVerifierResult =
        synchronized(lock) {
            if (state.devices.none { it.id == deviceId }) return SavePassphraseVerifierResult.UnknownDevice
            state.passphraseVerifier?.let { return SavePassphraseVerifierResult.Existing(it) }
            if (state.profileVaults.isNotEmpty()) return SavePassphraseVerifierResult.ExistingVaults
            update { it.copy(passphraseVerifier = verifier) }
            SavePassphraseVerifierResult.Saved(verifier)
        }

    fun saveProfileVault(deviceId: String, profileId: String, baseRevision: Long,
                         salt: String, nonce: String, ciphertext: String): SaveProfileVaultResult = synchronized(lock) {
        val device = state.devices.firstOrNull { it.id == deviceId }
        if (device == null || profileId !in device.profileIds ||
            state.profiles.none { it.id == profileId }) return SaveProfileVaultResult.NotAssigned
        val current = state.profileVaults.firstOrNull { it.profileId == profileId }
        val revision = current?.revision ?: 0L
        if (baseRevision != revision || revision == Long.MAX_VALUE) return SaveProfileVaultResult.Conflict
        val saved = ProfileVault(profileId, revision + 1, salt, nonce, ciphertext)
        update { s -> s.copy(profileVaults = s.profileVaults.filterNot { it.profileId == profileId } + saved) }
        SaveProfileVaultResult.Saved(saved)
    }

    fun setDeviceProfiles(deviceId: String, profileIds: List<String>): Device? = synchronized(lock) {
        val device = state.devices.firstOrNull { it.id == deviceId } ?: return null
        val known = state.profiles.map { it.id }.toSet()
        require(profileIds.distinct().size == profileIds.size && profileIds.all { it in known }) {
            "Invalid user assignment"
        }
        val updated = device.copy(profileIds = profileIds)
        update { s -> s.copy(devices = s.devices.map { if (it.id == deviceId) updated else it }) }
        updated
    }

    /** Registers a device and returns it with its plaintext bearer token (only ever returned once). */
    fun addDevice(name: String, model: String): Pair<Device, String> = synchronized(lock) {
        val token = randomToken()
        val now = System.currentTimeMillis()
        val device = Device(UUID.randomUUID().toString(), name, model, sha256(token), now, now)
        update { it.copy(devices = it.devices + device) }
        device to token
    }

    fun removeDevice(id: String) = synchronized(lock) {
        update { s -> s.copy(devices = s.devices.filterNot { it.id == id },
            issues = s.issues.filterNot { it.deviceId == id }) }
        Files.deleteIfExists(backupsDir.resolve("$id.json"))
    }

    /** Upserts by (device, profile, code); returns the issue id, or null for an unknown device. */
    fun reportIssue(deviceId: String, profileId: String?, userName: String?, code: String, message: String): String? =
        synchronized(lock) {
            if (state.devices.none { it.id == deviceId }) return null
            val now = System.currentTimeMillis()
            val existing = state.issues.firstOrNull { it.deviceId == deviceId && it.profileId == profileId && it.code == code }
            if (existing != null) {
                update { s -> s.copy(issues = s.issues.map {
                    if (it.id == existing.id) it.copy(message = message, userName = userName, lastSeen = now) else it
                }) }
                return existing.id
            }
            val issue = SyncIssue(UUID.randomUUID().toString(), deviceId, profileId, userName, code, message, now, now)
            update { s ->
                var issues = s.issues + issue
                while (issues.count { it.deviceId == deviceId } > MAX_ISSUES_PER_DEVICE) {
                    val own = issues.filter { it.deviceId == deviceId && it.id != issue.id }
                    val drop = own.filter { it.status == "dismissed" }.minByOrNull { it.lastSeen }
                        ?: own.minByOrNull { it.lastSeen } ?: break
                    issues = issues.filterNot { it.id == drop.id }
                }
                s.copy(issues = issues)
            }
            issue.id
        }

    /** Removes the device's issues matching every given filter; returns how many were removed. */
    fun clearIssues(deviceId: String, profileId: String?, code: String?): Int = synchronized(lock) {
        val matches = state.issues.filter {
            it.deviceId == deviceId && (profileId == null || it.profileId == profileId) && (code == null || it.code == code)
        }
        if (matches.isNotEmpty()) update { s -> s.copy(issues = s.issues - matches.toSet()) }
        matches.size
    }

    fun pendingResolutions(deviceId: String): List<SyncIssue> =
        state.issues.filter { it.deviceId == deviceId && it.resolution != null }

    /** ok removes the issue; otherwise the resolution is cleared and [message] (if any) replaces the text. */
    fun finishIssue(deviceId: String, issueId: String, ok: Boolean, message: String?): Boolean = synchronized(lock) {
        if (state.issues.none { it.id == issueId && it.deviceId == deviceId }) return false
        update { s ->
            if (ok) s.copy(issues = s.issues.filterNot { it.id == issueId })
            else s.copy(issues = s.issues.map {
                if (it.id == issueId) it.copy(resolution = null, message = message ?: it.message) else it
            })
        }
        true
    }

    fun dismissIssue(id: String): Boolean = changeIssue(id) { it.copy(status = "dismissed", resolution = null) }

    fun reopenIssue(id: String): Boolean = changeIssue(id) { it.copy(status = "open") }

    fun removeIssue(id: String): Boolean = synchronized(lock) {
        if (state.issues.none { it.id == id }) return false
        update { s -> s.copy(issues = s.issues.filterNot { it.id == id }) }
        true
    }

    fun clearDismissedIssues(): Int = synchronized(lock) {
        val count = state.issues.count { it.status == "dismissed" }
        if (count > 0) update { s -> s.copy(issues = s.issues.filterNot { it.status == "dismissed" }) }
        count
    }

    fun requestResolution(id: String, action: String): ResolveIssueResult = synchronized(lock) {
        val issue = state.issues.firstOrNull { it.id == id } ?: return ResolveIssueResult.NotFound
        if (issue.code !in RESOLVABLE_ISSUE_CODES ||
            issue.status != "open" || state.devices.none { it.id == issue.deviceId }) return ResolveIssueResult.NotResolvable
        val resolution = IssueResolution(action, System.currentTimeMillis())
        update { s -> s.copy(issues = s.issues.map { if (it.id == id) it.copy(resolution = resolution) else it }) }
        ResolveIssueResult.Requested
    }

    private fun changeIssue(id: String, transform: (SyncIssue) -> SyncIssue): Boolean = synchronized(lock) {
        if (state.issues.none { it.id == id }) return false
        update { s -> s.copy(issues = s.issues.map { if (it.id == id) transform(it) else it }) }
        true
    }

    fun deviceForToken(token: String): Device? {
        val hash = sha256(token)
        return state.devices.firstOrNull { MessageDigest.isEqual(it.tokenHash.toByteArray(), hash.toByteArray()) }
    }

    fun touchDevice(id: String) = synchronized(lock) {
        update { s -> s.copy(devices = s.devices.map { if (it.id == id) it.copy(lastSeen = System.currentTimeMillis()) else it }) }
    }

    fun saveBackup(deviceId: String, backup: JsonElement) {
        writeAtomically(backupsDir.resolve("$deviceId.json"), json.encodeToString(JsonElement.serializer(), backup))
    }

    fun loadBackup(deviceId: String): JsonElement? {
        val file = backupsDir.resolve("$deviceId.json")
        return if (Files.exists(file)) json.parseToJsonElement(Files.readString(file)) else null
    }

    fun hasBackup(deviceId: String): Boolean = Files.exists(backupsDir.resolve("$deviceId.json"))

    private fun update(transform: (State) -> State) {
        val next = transform(state)
        save(next)
        state = next
    }

    private fun save(value: State = state) = writeAtomically(stateFile, json.encodeToString(State.serializer(), value))

    private fun writeAtomically(target: Path, content: String) {
        val tmp = target.resolveSibling("${target.fileName}.tmp")
        Files.writeString(tmp, content)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun newAdmin(username: String, password: String): Admin {
        val salt = ByteArray(16).also { random.nextBytes(it) }
        return Admin(username, hashPassword(password, salt), Base64.getEncoder().encodeToString(salt))
    }

    companion object {
        private val random = SecureRandom()

        fun randomToken(bytes: Int = 32): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also { random.nextBytes(it) })

        fun sha256(value: String): String =
            Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

        private fun hashPassword(password: String, salt: ByteArray): String {
            val spec = PBEKeySpec(password.toCharArray(), salt, 210_000, 256)
            val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return Base64.getEncoder().encodeToString(hash)
        }
    }
}
