package app.syncfile.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/** Тексты интерфейса: язык из настроек («как в системе», русский, English). */
object T {
    /** "" — как в системе, "ru", "en". Меняется на лету: окно перерисовывается само. */
    var lang by mutableStateOf(Settings.language)

    val isRu: Boolean get() = when (lang) {
        "ru" -> true
        "en" -> false
        else -> Locale.getDefault().language in setOf("ru", "uk", "be", "kk")
    }
    private val ru get() = isRu

    fun setLanguage(tag: String) { Settings.language = tag; lang = tag }

    val language get() = t("Language", "Язык")
    fun langLabel(tag: String) = when (tag) { "ru" -> "Русский"; "en" -> "English"; else -> t("As on device", "Как в системе") }

    private fun t(en: String, r: String) = if (ru) r else en

    val appTitle get() = "SyncFile"
    val tray get() = t("SyncFile — file sharing", "SyncFile — обмен файлами")
    val open get() = t("Open", "Открыть")
    val quit get() = t("Quit", "Выход")
    val receiving get() = t("Receiving", "Приём")
    val ready get() = t("Ready to receive", "Готов к приёму")
    val off get() = t("Receiving is off", "Приём выключен")
    val busy get() = t("Receiving a file…", "Принимаю файл…")
    val codeLabel get() = t("Code for the phone", "Код для телефона")
    val codeHint get() = t(
        "On the phone: Share → SyncFile: send → this computer. The code is entered once.",
        "На телефоне: Поделиться → SyncFile: отправить → этот компьютер. Код вводится один раз.",
    )
    val newCode get() = t("New code", "Новый код")
    val openFolder get() = t("Open folder", "Открыть папку")
    val savedTo get() = t("Files are saved to", "Файлы сохраняются в")
    val recent get() = t("Recently received", "Недавно получено")
    val nothingYet get() = t("Nothing yet", "Пока ничего")
    val send get() = t("Send to phone", "Отправить на телефон")
    val dropHere get() = t("Drop files here or click to choose", "Перетащи файлы сюда или нажми, чтобы выбрать")
    val chooseFiles get() = t("Choose files", "Выбрать файлы")
    val chooseDevice get() = t("Where to send", "Куда отправить")
    val searching get() = t("Looking for devices on your network…", "Ищу устройства в сети…")
    val noneFound get() = t(
        "Nothing found. On the phone open SyncFile → «Receive files». Both devices must be on the same network.",
        "Ничего не найдено. На телефоне открой SyncFile → «Принять файлы». Устройства должны быть в одной сети.",
    )
    val searchAgain get() = t("Search again", "Искать ещё раз")
    val manual get() = t("Enter address", "Ввести адрес")
    val manualHint get() = t("For example 192.168.1.50", "Например 192.168.1.50")
    val enterCode get() = t("Code from the device", "Код с устройства")
    val enterCodeHint get() = t("Enter the code shown on the phone in SyncFile → «Receive files».", "Введи код, который показан на телефоне в SyncFile → «Принять файлы».")
    val wrongCode get() = t("Wrong code", "Неверный код")
    val locked get() = t("Too many wrong codes. The device blocked access for 15 minutes.", "Слишком много неверных кодов. Устройство закрыло доступ на 15 минут.")
    val noSpace get() = t("Not enough space on the device", "На устройстве не хватает места")
    val cancel get() = t("Cancel", "Отмена")
    val ok get() = t("OK", "OK")
    val stop get() = t("Stop", "Остановить")
    val close get() = t("Close", "Закрыть")
    val paired get() = t("paired", "привязан")
    val files get() = t("files", "файлов")
    fun sendingTo(name: String) = t("Sending to $name", "Отправляю на $name")
    fun sentTo(name: String, ok: Int, total: Int) = t("Sent to $name: $ok of $total", "Отправлено на $name: $ok из $total")
    val stopped get() = t("Sending stopped", "Отправка остановлена")
    fun errors(n: Int) = t(", errors: $n", ", ошибок: $n")
    fun from(device: String) = t("from $device", "с $device")
    fun unreachable(msg: String) = t("Couldn't connect: $msg", "Не удалось подключиться: $msg")
    val portBusy get() = t(
        "Port 8766 is busy — is SyncFile already running?",
        "Порт 8766 занят — возможно, SyncFile уже запущен.",
    )
    val firewall get() = t(
        "If Windows asks about the firewall, allow access on private networks — otherwise the phone won't see the computer.",
        "Если Windows спросит про брандмауэр, разреши доступ в частных сетях — иначе телефон не увидит компьютер.",
    )
}
