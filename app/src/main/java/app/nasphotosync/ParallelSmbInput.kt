package app.nasphotosync

import com.hierynomus.smbj.share.File
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Читает файл с SMB кусками, запрашивая несколько кусков сразу.
 * Обычное чтение smbj ждёт ответ на каждый кусок, прежде чем просить следующий,
 * и на одном большом файле сеть большую часть времени простаивает.
 */
class ParallelSmbInput(
    private val file: File,
    private val size: Long,
    private val chunk: Int = CHUNK,
    inFlight: Int = IN_FLIGHT,
) : InputStream() {

    companion object {
        const val CHUNK = 2 * 1024 * 1024
        const val IN_FLIGHT = 4
    }

    private val pool: ExecutorService = Executors.newFixedThreadPool(inFlight)
    private val queue = ArrayDeque<Future<ByteArray>>()
    private val depth = inFlight
    private var nextOffset = 0L
    private var buf: ByteArray? = null
    private var pos = 0
    private var closed = false

    init {
        repeat(depth) { submitNext() }
    }

    private fun submitNext() {
        if (nextOffset >= size) return
        val off = nextOffset
        val len = minOf(chunk.toLong(), size - off).toInt()
        nextOffset += len
        queue.add(pool.submit<ByteArray> { readFully(off, len) })
    }

    /** Кусок целиком: сервер может вернуть меньше, чем просили. */
    private fun readFully(off: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        var done = 0
        while (done < len) {
            val n = file.read(out, off + done, done, len - done)
            if (n <= 0) break
            done += n
        }
        return if (done == len) out else out.copyOf(done)
    }

    private fun fill(): Boolean {
        while (buf == null || pos >= buf!!.size) {
            val f = queue.poll() ?: return false
            buf = try {
                f.get()
            } catch (e: ExecutionException) {
                val c = e.cause
                throw if (c is IOException) c else IOException(c?.message ?: "read failed", c)
            }
            pos = 0
            submitNext()
        }
        return true
    }

    override fun read(): Int {
        if (closed || !fill()) return -1
        return buf!![pos++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (closed || !fill()) return -1
        val n = minOf(len, buf!!.size - pos)
        System.arraycopy(buf!!, pos, b, off, n)
        pos += n
        return n
    }

    override fun close() {
        if (closed) return
        closed = true
        queue.forEach { it.cancel(true) }
        queue.clear()
        pool.shutdownNow()
    }
}
