package app.nasphotosync

import android.content.Context
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Отправка выбранных файлов на телевизор, по одному. Работает и при выключенном экране. */
class SendWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    data class Item(val uri: String, val name: String, val size: Long)

    companion object {
        const val UNIQUE = "send-to-tv"
        private const val KEY_LIST = "list"
        private const val KEY_ADDRESS = "address"
        private const val KEY_CODE = "code"
        private const val KEY_NAME = "name"
        const val KEY_RECEIVER = "receiver"
        /** Код на получателе сменился: с какого файла продолжить после ввода нового. */
        const val KEY_CODE_CHANGED_AT = "codeChangedAt"
        private const val DONE_NOTIF_ID = 5

        /** Ставит отправку в очередь и возвращает её id, чтобы экран следил именно за ней. */
        fun start(ctx: Context, items: List<Item>, address: String, code: String, receiverName: String): java.util.UUID {
            val arr = JSONArray()
            for (i in items) arr.put(JSONObject().put("u", i.uri).put("n", i.name).put("s", i.size))
            val f = File(ctx.cacheDir, "send-${System.currentTimeMillis()}.json").apply { writeText(arr.toString()) }
            val req = OneTimeWorkRequestBuilder<SendWorker>()
                .setInputData(workDataOf(KEY_LIST to f.path, KEY_ADDRESS to address, KEY_CODE to code, KEY_NAME to receiverName))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .addTag(UNIQUE)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
            return req.id
        }

        fun stop(ctx: Context) = WorkManager.getInstance(ctx).cancelUniqueWork(UNIQUE)
    }

    private val ctx = applicationContext
    private val receiverName = inputData.getString(KEY_NAME) ?: "TV"
    private val notifier = CopyNotifier(ctx, id, str(R.string.send_to, receiverName))

    override suspend fun getForegroundInfo(): ForegroundInfo = notifier.foreground(str(R.string.send_to, receiverName))

    override suspend fun doWork(): Result = try {
        work()
    } finally {
        notifier.close()
    }

    private suspend fun work(): Result = withContext(Dispatchers.IO) {
        val listFile = File(inputData.getString(KEY_LIST) ?: return@withContext Result.failure())
        val address = inputData.getString(KEY_ADDRESS) ?: return@withContext Result.failure()
        val code = inputData.getString(KEY_CODE) ?: return@withContext Result.failure()
        val items = runCatching {
            val arr = JSONArray(listFile.readText())
            (0 until arr.length()).map { arr.getJSONObject(it).let { o -> Item(o.getString("u"), o.getString("n"), o.getLong("s")) } }
        }.getOrDefault(emptyList())
        listFile.delete()

        runCatching { setForeground(notifier.foreground(str(R.string.send_to, receiverName))) }
        val p = CopyProgress(this@SendWorker, notifier, items.size, items.sumOf { it.size })
        var sent = 0
        var codeChangedAt = -1
        try {
            val parts = ReceiverClient.info(address)?.parts == true
            for ((i, item) in items.withIndex()) {
                if (isStopped) break
                p.startFile(i, item.name)
                val done = java.util.concurrent.atomic.AtomicLong()
                try {
                    // Большой файл и получатель умеет — кусками в 4 потока, иначе одним потоком
                    if (parts && item.size >= ReceiverClient.PARTS_FROM && sendInParts(address, code, item, done, p)) {
                        // отправлено
                    } else {
                        p.onBytes(-done.getAndSet(0).toInt())
                        val input = ctx.contentResolver.openInputStream(Uri.parse(item.uri))
                            ?: throw java.io.IOException(str(R.string.err_open_write))
                        input.use {
                            ReceiverClient.upload(address, code, item.name, item.size, CountingStream(it) { n -> done.addAndGet(n.toLong()); p.onBytes(n) })
                        }
                    }
                    sent++
                    p.fileCopied()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ReceiverClient.BadCodeException) {
                    // Код на получателе сменили: остальные файлы с этим кодом тоже не пройдут
                    codeChangedAt = i
                    AppLog.add(ctx, str(R.string.send_code_changed))
                    break
                } catch (e: Exception) {
                    p.skipFile(done.get(), item.size)
                    AppLog.add(ctx, str(R.string.log_send_file_error, item.name, e.message ?: e.javaClass.simpleName))
                }
            }
            p.logAverage(ctx)
        } catch (e: CancellationException) {
            AppLog.add(ctx, str(R.string.send_stopped))
            throw e
        }
        AppLog.add(ctx, str(R.string.log_send_done, receiverName, sent, items.size))
        if (codeChangedAt >= 0) showText(str(R.string.send_code_changed_notif, receiverName))
        else showDone(sent, items.size, p.errors)
        Result.success(
            Data.Builder()
                .putInt(CopyKeys.DONE, sent)
                .putInt(CopyKeys.TOTAL, items.size)
                .putInt(CopyKeys.ERRORS, p.errors)
                .putString(KEY_RECEIVER, receiverName)
                .putInt(KEY_CODE_CHANGED_AT, codeChangedAt)
                .build()
        )
    }

    /** Итог в шторке: видно, что отправка закончилась, даже если экран уже закрыт. */
    private fun showDone(sent: Int, total: Int, errors: Int) =
        showText(str(R.string.send_done, receiverName, sent, total) + if (errors > 0) str(R.string.send_done_errors, errors) else "")

    private fun showText(text: String) {
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        val ch = "send-done"
        nm.createNotificationChannel(android.app.NotificationChannel(ch, str(R.string.send_title), android.app.NotificationManager.IMPORTANCE_LOW))
        val n = androidx.core.app.NotificationCompat.Builder(ctx, ch)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(str(R.string.app_name))
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(DONE_NOTIF_ID, n) }
    }

    /**
     * Отправка кусками. false — файл нельзя читать с произвольного места (некоторые приложения
     * отдают его только потоком), тогда отправим обычным способом.
     */
    private fun sendInParts(
        address: String, code: String, item: Item, done: java.util.concurrent.atomic.AtomicLong, p: CopyProgress,
    ): Boolean {
        val pfd = runCatching { ctx.contentResolver.openFileDescriptor(Uri.parse(item.uri), "r") }.getOrNull() ?: return false
        pfd.use {
            val ch = java.io.FileInputStream(it.fileDescriptor).channel
            val seekable = runCatching { ch.size() == item.size }.getOrDefault(false)
            if (!seekable) return false
            ReceiverClient.uploadParts(address, code, item.name, item.size, ch,
                { n -> done.addAndGet(n.toLong()); p.onBytes(n) }, { isStopped })
            return true
        }
    }
}
