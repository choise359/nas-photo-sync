package app.nasphotosync

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.auth.NtlmAuthenticator
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/** Подключение к папке на NAS по SMB2/3. */
class SmbSource(private val cfg: NasConfig) : MediaSource {

    private val client = SMBClient(
        SmbConfig.builder()
            // На Android нужные алгоритмы (MD4 для NTLM) берём из BouncyCastle напрямую.
            .withSecurityProvider(BCSecurityProvider())
            .withAuthenticators(NtlmAuthenticator.Factory())
            .withTimeout(60, TimeUnit.SECONDS)
            .withSoTimeout(60, TimeUnit.SECONDS)
            .build()
    )
    private val connection: Connection
    private val session: Session
    private val share: DiskShare

    init {
        try {
            connection = client.connect(cfg.host.trim())
            session = connection.authenticate(
                AuthenticationContext(cfg.user.trim(), cfg.password.toCharArray(), null)
            )
            share = session.connectShare(cfg.share) as DiskShare
        } catch (e: Exception) {
            runCatching { client.close() }
            throw e
        }
    }

    override fun walk(isCancelled: () -> Boolean, onFile: (RemoteFile) -> Unit) {
        walkDir(cfg.smbPath, isCancelled, onFile)
    }

    private fun walkDir(dir: String, isCancelled: () -> Boolean, onFile: (RemoteFile) -> Unit) {
        if (isCancelled()) return
        for (info in share.list(dir)) {
            val name = info.fileName
            if (name == "." || name == ".." || isServiceEntry(name)) continue
            val full = if (dir.isEmpty()) name else "$dir\\$name"
            val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
            if (isDir) {
                walkDir(full, isCancelled, onFile)
            } else if (MediaTypes.isMedia(name)) {
                val modified = info.lastWriteTime.toEpochMillis()
                val created = info.creationTime.toEpochMillis()
                onFile(RemoteFile(full, full, name, info.endOfFile, modified, maxOf(modified, created)))
            }
            if (isCancelled()) return
        }
    }

    override fun <T> read(f: RemoteFile, block: (InputStream) -> T): T =
        share.openFile(
            f.locator,
            EnumSet.of(AccessMask.GENERIC_READ),
            null,
            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
            SMB2CreateDisposition.FILE_OPEN,
            null,
        ).use { file -> file.inputStream.use(block) }

    override fun close() {
        runCatching { share.close() }
        runCatching { session.close() }
        runCatching { connection.close() }
        runCatching { client.close() }
    }

    private fun isServiceEntry(name: String): Boolean =
        name.startsWith("@") ||        // @eaDir: миниатюры Synology
        name.startsWith("#") ||        // #recycle, #snapshot
        name.startsWith(".") ||
        name.startsWith("SYNOFILE_THUMB") ||
        name.startsWith("SYNOPHOTO_")
}
