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
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import java.io.Closeable
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * Режим «Файлы»: обзор всего NAS (все общие папки), а не только папки с фото.
 * Пути внутри — "share/dir/file" через прямой слэш.
 */
class SmbBrowser(cfg: NasConfig) : Closeable {

    data class Item(val name: String, val path: String, val isDir: Boolean, val size: Long, val modified: Long)

    private val client = SMBClient(
        SmbConfig.builder()
            .withSecurityProvider(BCSecurityProvider())
            .withAuthenticators(NtlmAuthenticator.Factory())
            .withTimeout(20, TimeUnit.SECONDS)
            .withSoTimeout(20, TimeUnit.SECONDS)
            // Крупные блоки чтения: меньше запросов на каждый файл
            .withReadBufferSize(4 * 1024 * 1024)
            .build()
    )
    private val connection: Connection
    private val session: Session
    private val shares = HashMap<String, DiskShare>()

    init {
        try {
            connection = client.connect(cfg.host.trim())
            session = connection.authenticate(
                AuthenticationContext(cfg.user.trim(), cfg.password.toCharArray(), null)
            )
        } catch (e: Exception) {
            runCatching { client.close() }
            throw e
        }
    }

    // Файлы теперь читаются из нескольких потоков сразу
    private fun disk(name: String): DiskShare = synchronized(shares) {
        shares.getOrPut(name.lowercase()) { session.connectShare(name) as DiskShare }
    }

    /** Общие папки NAS. Пустой список — сервер не дал их перечислить. */
    fun listShares(): List<String> = try {
        val transport = SMBTransportFactories.SRVSVC.getTransport(session)
        ServerService(transport).shares0
            .map { it.netName }
            .filter { !it.endsWith("$") }
            .sortedBy { it.lowercase() }
    } catch (e: Exception) {
        emptyList()
    }

    /** Проверяет, что общая папка открывается. */
    fun canOpenShare(name: String): Boolean = runCatching { disk(name); true }.getOrDefault(false)

    fun list(path: String): List<Item> {
        val (share, rel) = split(path)
        val result = ArrayList<Item>()
        for (info in disk(share).list(rel)) {
            val name = info.fileName
            if (name == "." || name == ".." || isServiceEntry(name)) continue
            val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
            result.add(Item(name, "$path/$name", isDir, if (isDir) 0 else info.endOfFile, info.lastWriteTime.toEpochMillis()))
        }
        return result.sortedWith(compareBy<Item>({ !it.isDir }, { it.name.lowercase() }))
    }

    /** Все файлы внутри папки, со всеми подпапками. */
    /** Обходит папку со всеми подпапками. Закрытые подпапки пропускаются и пишутся в журнал. */
    fun walk(path: String, isCancelled: () -> Boolean, onFile: (Item) -> Unit) {
        walk(path, true, isCancelled, onFile)
    }

    private fun walk(path: String, top: Boolean, isCancelled: () -> Boolean, onFile: (Item) -> Unit) {
        if (isCancelled()) return
        val items = try {
            list(path)
        } catch (e: Exception) {
            if (top) throw e
            AppLog.add(App.ctx, str(R.string.log_dir_skipped, path, e.message ?: e.javaClass.simpleName))
            return
        }
        for (it in items) {
            if (isCancelled()) return
            if (it.isDir) walk(it.path, false, isCancelled, onFile) else onFile(it)
        }
    }

    fun <T> read(path: String, block: (InputStream) -> T): T {
        val (share, rel) = split(path)
        return disk(share).openFile(
            rel,
            EnumSet.of(AccessMask.GENERIC_READ),
            null,
            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
            SMB2CreateDisposition.FILE_OPEN,
            null,
        ).use { file -> ParallelSmbInput(file, file.fileInformation.standardInformation.endOfFile).use(block) }
    }

    /** Параметры подключения для журнала: по ним видно, не тормозит ли подпись или шифрование. */
    fun info(): String {
        val np = connection.negotiatedProtocol
        val sc = session.sessionContext
        fun onOff(b: Boolean) = str(if (b) R.string.word_on else R.string.word_off)
        return str(R.string.log_smb_info, np.dialect.toString(), onOff(sc.isSigningRequired), onOff(sc.isEncryptData),
            formatBytes(minOf(np.maxReadSize.toLong(), 4L * 1024 * 1024)))
    }

    override fun close() {
        shares.values.forEach { runCatching { it.close() } }
        runCatching { session.close() }
        runCatching { connection.close() }
        runCatching { client.close() }
    }

    companion object {
        /** "share/a/b" → ("share", "a\\b") */
        fun split(path: String): Pair<String, String> {
            val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
            return (parts.firstOrNull() ?: "") to parts.drop(1).joinToString("\\")
        }

        fun isServiceEntry(name: String): Boolean =
            name.startsWith("@") || name.startsWith("#") || name.startsWith(".") ||
                name.startsWith("SYNOFILE_THUMB") || name.startsWith("SYNOPHOTO_")
    }
}
