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
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import java.util.concurrent.TimeUnit

/** Подключение к папке на NAS по SMB2/3. */
class SmbSource(private val cfg: NasConfig) : MediaSource {

    private val client = SMBClient(
        SmbConfig.builder()
            // На Android нужные алгоритмы (MD4 для NTLM) берём из BouncyCastle напрямую.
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

    override val progress = WalkProgress()

    /**
     * Обходит папку со всеми подпапками. Папки запрашиваются параллельно (до [PARALLEL] сразу):
     * через VPN или медленный Wi‑Fi каждый запрос ждёт ответа, и по одному это очень долго.
     * [onFile] вызывается только из этого потока.
     */
    override fun walk(isCancelled: () -> Boolean, onFile: (RemoteFile) -> Unit) {
        val pool = Executors.newFixedThreadPool(PARALLEL)
        val done = ExecutorCompletionService<Pair<String, Result<List<FileIdBothDirectoryInformation>>>>(pool)
        var inFlight = 0
        fun submit(dir: String) {
            done.submit { dir to runCatching { share.list(dir) } }
            inFlight++
        }
        try {
            submit(cfg.smbPath)
            while (inFlight > 0 && !isCancelled()) {
                val (dir, res) = done.take().get()
                inFlight--
                val e = res.exceptionOrNull()
                if (e != null) {
                    // Корневая папка обязательна, а закрытую подпапку просто пропускаем.
                    if (dir == cfg.smbPath) throw e
                    progress.skipped.incrementAndGet()
                    AppLog.add(App.ctx, str(R.string.log_dir_skipped, dir.replace('\\', '/'), e.message ?: e.javaClass.simpleName))
                    continue
                }
                val list = res.getOrThrow()
                progress.dirs.incrementAndGet()
                for (info in list) {
                    val name = info.fileName
                    if (name == "." || name == ".." || isServiceEntry(name)) continue
                    val full = if (dir.isEmpty()) name else "$dir\\$name"
                    val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                    if (isDir) {
                        submit(full)
                    } else if (MediaTypes.isMedia(name)) {
                        progress.files.incrementAndGet()
                        val modified = info.lastWriteTime.toEpochMillis()
                        val created = info.creationTime.toEpochMillis()
                        onFile(RemoteFile(full, full, name, info.endOfFile, modified, maxOf(modified, created)))
                    }
                }
            }
        } finally {
            pool.shutdownNow()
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
        ).use { file -> ParallelSmbInput(file, file.fileInformation.standardInformation.endOfFile).use(block) }

    /** Параметры подключения для журнала: по ним видно, не тормозит ли подпись или шифрование. */
    fun info(): String {
        val np = connection.negotiatedProtocol
        val sc = session.sessionContext
        fun onOff(b: Boolean) = str(if (b) R.string.word_on else R.string.word_off)
        return str(R.string.log_smb_info, np.dialect.toString(), onOff(sc.isSigningRequired), onOff(sc.isEncryptData),
            formatBytes(minOf(np.maxReadSize.toLong(), 4L * 1024 * 1024)))
    }

    override fun close() {
        runCatching { share.close() }
        runCatching { session.close() }
        runCatching { connection.close() }
        runCatching { client.close() }
    }

    companion object {
        /** Сколько папок запрашивать одновременно. */
        private const val PARALLEL = 8
    }

    private fun isServiceEntry(name: String): Boolean =
        name.startsWith("@") ||        // @eaDir: миниатюры Synology
        name.startsWith("#") ||        // #recycle, #snapshot
        name.startsWith(".") ||
        name.startsWith("SYNOFILE_THUMB") ||
        name.startsWith("SYNOPHOTO_")
}
