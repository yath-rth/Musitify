package com.yatharth.musitify.auth

import com.sun.jna.platform.win32.Crypt32Util
import com.yatharth.musitify.platform.AppPaths
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64

/** Who is signed in on this device. Everything but the token is non-secret. */
data class StoredSession(
    val token: String,
    val userId: String,
    val username: String,
    val deviceId: String,
    val expiresAt: Long,
)

/**
 * Keeps the session in `%APPDATA%\Musitify\session.json`, not in the SQLite Settings table.
 * The token is encrypted with Windows DPAPI, so only this Windows user on this machine can
 * read it; a copied file is useless elsewhere. Off Windows (dev only) the file is limited to
 * the owner instead.
 *
 * The decrypted token is held in memory so the OkHttp interceptor never blocks on disk.
 */
class TokenStore(
    private val file: File = File(AppPaths.dataDir, "session.json"),
) {
    @Serializable
    private data class OnDisk(
        val token: String? = null, // base64 DPAPI blob (or plain on non-Windows)
        val protected: Boolean = false,
        val userId: String? = null,
        val username: String? = null,
        val deviceId: String? = null,
        val expiresAt: Long = 0,
        val lastUserId: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    @Volatile private var disk: OnDisk = read()
    @Volatile private var session: StoredSession? = decode(disk)

    fun token(): String? = session?.token

    fun session(): StoredSession? = session

    /** The account that last signed in here. Kept after logout to detect an account switch. */
    fun lastUserId(): String? = disk.lastUserId

    fun save(newSession: StoredSession) = synchronized(lock) {
        val (blob, isProtected) = protect(newSession.token)
        write(
            OnDisk(
                token = blob,
                protected = isProtected,
                userId = newSession.userId,
                username = newSession.username,
                deviceId = newSession.deviceId,
                expiresAt = newSession.expiresAt,
                lastUserId = newSession.userId,
            )
        )
        session = newSession
    }

    /** Forgets the token and identity. Returns true if there was a session to clear. */
    fun clear(): Boolean = synchronized(lock) {
        val had = session != null
        write(OnDisk(lastUserId = disk.lastUserId))
        session = null
        had
    }

    private fun decode(d: OnDisk): StoredSession? {
        val blob = d.token ?: return null
        val token = try {
            if (d.protected) {
                String(Crypt32Util.cryptUnprotectData(Base64.getDecoder().decode(blob)), Charsets.UTF_8)
            } else blob
        } catch (e: Throwable) {
            System.err.println("TokenStore: stored token could not be decrypted; signing out")
            return null
        }
        return StoredSession(
            token = token,
            userId = d.userId ?: return null,
            username = d.username.orEmpty(),
            deviceId = d.deviceId.orEmpty(),
            expiresAt = d.expiresAt,
        )
    }

    private fun protect(token: String): Pair<String, Boolean> =
        if (isWindows) {
            val sealed = Crypt32Util.cryptProtectData(token.toByteArray(Charsets.UTF_8))
            Base64.getEncoder().encodeToString(sealed) to true
        } else token to false

    private fun read(): OnDisk = try {
        if (file.isFile) json.decodeFromString<OnDisk>(file.readText()) else OnDisk()
    } catch (e: Exception) {
        System.err.println("TokenStore: unreadable session file (${e.message}); starting signed out")
        OnDisk()
    }

    private fun write(d: OnDisk) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(d))
        if (!isWindows) runCatching {
            Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------"))
        }
        Files.move(
            tmp.toPath(), file.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
        )
        disk = d
    }

    private companion object {
        val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    }
}
