package app.syncfile.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/** Тексты интерфейса на шести языках. Смена языка сразу перерисовывает окно. */
object T {
    /** Код языка → его название на нём самом. */
    val languages = listOf("ru" to "Русский", "en" to "English", "es" to "Español", "fr" to "Français", "it" to "Italiano", "zh" to "中文")
    private val system: Locale = Locale.getDefault()

    /** Выбор в настройках; пусто — как в системе. */
    var choice by mutableStateOf(Settings.language)
        private set

    fun choose(code: String) {
        choice = code
        Settings.language = code
        applyLocale()
    }

    fun applyLocale() = Locale.setDefault(if (choice.isEmpty()) system else Locale.forLanguageTag(choice))

    val lang: String get() = choice.ifEmpty {
        when (val l = system.language) {
            "uk", "be", "kk" -> "ru"
            else -> if (languages.any { it.first == l }) l else "en"
        }
    }

    private fun t(en: String, ru: String, es: String, fr: String, it: String, zh: String) = when (lang) {
        "ru" -> ru; "es" -> es; "fr" -> fr; "it" -> it; "zh" -> zh; else -> en
    }

    fun units(): List<String> = when (lang) {
        "ru" -> listOf("Б", "КБ", "МБ", "ГБ", "ТБ")
        "fr" -> listOf("o", "Ko", "Mo", "Go", "To")
        else -> listOf("B", "KB", "MB", "GB", "TB")
    }
    val mbit: String get() = if (lang == "ru") "Мбит/с" else "Mbit/s"

    val appTitle: String get() = t("SyncFile", "SyncFile", "SyncFile", "SyncFile", "SyncFile", "SyncFile")
    val tray: String get() = t("SyncFile — file sharing", "SyncFile — обмен файлами", "SyncFile: intercambio de archivos", "SyncFile – partage de fichiers", "SyncFile: condivisione file", "SyncFile 文件传输")
    val open: String get() = t("Open", "Открыть", "Abrir", "Ouvrir", "Apri", "打开")
    val quit: String get() = t("Quit", "Выход", "Salir", "Quitter", "Esci", "退出")
    val receiving: String get() = t("Receiving", "Приём", "Recepción", "Réception", "Ricezione", "接收")
    val ready: String get() = t("Ready to receive", "Готов к приёму", "Listo para recibir", "Prêt à recevoir", "Pronto a ricevere", "可以接收")
    val off: String get() = t("Receiving is off", "Приём выключен", "Recepción desactivada", "Réception désactivée", "Ricezione disattivata", "接收已关闭")
    val offHint: String get() = t("Devices on the network don’t see this computer.", "Другие устройства не видят этот компьютер.", "Los demás dispositivos no ven este ordenador.", "Les autres appareils ne voient pas cet ordinateur.", "Gli altri dispositivi non vedono questo computer.", "其他设备看不到这台电脑。")
    val turnOn: String get() = t("Turn on receiving", "Включить приём", "Activar recepción", "Activer la réception", "Attiva ricezione", "开启接收")
    val turnOff: String get() = t("Turn off receiving", "Выключить приём", "Desactivar recepción", "Désactiver la réception", "Disattiva ricezione", "关闭接收")
    val busy: String get() = t("Receiving a file…", "Принимаю файл…", "Recibiendo un archivo…", "Réception d’un fichier…", "Ricezione di un file…", "正在接收文件…")
    val codeLabel: String get() = t("Code for the phone", "Код для телефона", "Código para el teléfono", "Code pour le téléphone", "Codice per il telefono", "手机所需代码")
    val codeHint: String get() = t("On the phone: Share → SyncFile: send → this computer. The code is entered once.", "На телефоне: Поделиться → SyncFile: отправить → этот компьютер. Код вводится один раз.", "En el teléfono: Compartir → SyncFile: enviar → este ordenador. El código se introduce una sola vez.", "Sur le téléphone : Partager → SyncFile : envoyer → cet ordinateur. Le code n’est saisi qu’une fois.", "Sul telefono: Condividi → SyncFile: invia → questo computer. Il codice si inserisce una sola volta.", "在手机上：分享 → SyncFile：发送 → 此电脑。代码只需输入一次。")
    val newCode: String get() = t("New code", "Новый код", "Código nuevo", "Nouveau code", "Nuovo codice", "新代码")
    val openFolder: String get() = t("Open folder", "Открыть папку", "Abrir carpeta", "Ouvrir le dossier", "Apri cartella", "打开文件夹")
    val showFile: String get() = t("Show file", "Показать файл", "Mostrar archivo", "Afficher le fichier", "Mostra file", "显示文件")
    val savedTo: String get() = t("Files are saved to", "Файлы сохраняются в", "Los archivos se guardan en", "Fichiers enregistrés dans", "I file vengono salvati in", "文件保存在")
    val goToFiles: String get() = t("Go to files", "Перейти к файлам", "Ir a los archivos", "Voir les fichiers", "Vai ai file", "查看文件")
    val codeChanged: String get() = t(
        "The code on the device has changed. Enter the new code from its screen.",
        "Код на устройстве сменился. Введи новый код с его экрана.",
        "El código del dispositivo ha cambiado. Introduce el nuevo código de su pantalla.",
        "Le code de l'appareil a changé. Saisissez le nouveau code affiché sur son écran.",
        "Il codice del dispositivo è cambiato. Inserisci il nuovo codice dal suo schermo.",
        "设备上的代码已更改。请输入其屏幕上显示的新代码。",
    )
    val pairedTitle: String get() = t("Paired devices", "Привязанные устройства", "Dispositivos vinculados", "Appareils associés", "Dispositivi associati", "已配对设备")
    val pairedEmpty: String get() = t("No paired devices yet", "Пока нет привязанных устройств", "Aún no hay dispositivos vinculados", "Aucun appareil associé", "Nessun dispositivo associato", "暂无已配对设备")
    val forget: String get() = t("Forget", "Забыть", "Olvidar", "Oublier", "Dimentica", "忘记")
    val pairedHint: String get() = t(
        "The saved code is removed; next time SyncFile asks for it again.",
        "Сохранённый код удалится, при следующей отправке SyncFile спросит его заново.",
        "Se borra el código guardado; la próxima vez SyncFile lo pedirá de nuevo.",
        "Le code enregistré est supprimé ; la prochaine fois, SyncFile le redemandera.",
        "Il codice salvato viene eliminato; la prossima volta SyncFile lo chiederà di nuovo.",
        "已保存的代码将被删除，下次发送时 SyncFile 会重新询问。",
    )
    val recent: String get() = t("Recently received", "Недавно получено", "Recibidos hace poco", "Reçus récemment", "Ricevuti di recente", "最近接收")
    val nothingYet: String get() = t("Nothing yet", "Пока ничего", "Todavía nada", "Rien pour l’instant", "Ancora niente", "暂无内容")
    val send: String get() = t("Send to phone", "Отправить на телефон", "Enviar al teléfono", "Envoyer vers le téléphone", "Invia al telefono", "发送到手机")
    val dropHere: String get() = t("Drop files here or click to choose", "Перетащи файлы сюда или нажми, чтобы выбрать", "Arrastra archivos aquí o haz clic para elegir", "Déposez des fichiers ici ou cliquez pour choisir", "Trascina qui i file o fai clic per scegliere", "将文件拖到此处，或点击选择")
    val dropNow: String get() = t("Release to add the files", "Отпусти, чтобы добавить файлы", "Suelta para añadir los archivos", "Relâchez pour ajouter les fichiers", "Rilascia per aggiungere i file", "松开以添加文件")
    val chooseFiles: String get() = t("Choose files", "Выбрать файлы", "Elegir archivos", "Choisir des fichiers", "Scegli file", "选择文件")
    val chooseDevice: String get() = t("Where to send", "Куда отправить", "Dónde enviar", "Destination", "Dove inviare", "发送到")
    val searching: String get() = t("Looking for devices on your network…", "Ищу устройства в сети…", "Buscando dispositivos en la red…", "Recherche d’appareils sur le réseau…", "Ricerca di dispositivi in rete…", "正在网络中查找设备…")
    val noneFound: String get() = t("Nothing found. On the phone open SyncFile → «Receive». Both devices must be on the same network.", "Ничего не найдено. На телефоне открой SyncFile → «Принять». Устройства должны быть в одной сети.", "No se encontró nada. En el teléfono abre SyncFile → «Recibir». Ambos dispositivos deben estar en la misma red.", "Rien trouvé. Sur le téléphone, ouvrez SyncFile → « Recevoir ». Les deux appareils doivent être sur le même réseau.", "Nessun dispositivo trovato. Sul telefono apri SyncFile → «Ricevi». I due dispositivi devono essere sulla stessa rete.", "未找到设备。请在手机上打开 SyncFile →“接收”。两台设备须在同一网络。")
    val searchAgain: String get() = t("Search again", "Искать ещё раз", "Buscar de nuevo", "Rechercher à nouveau", "Cerca di nuovo", "重新搜索")
    val manual: String get() = t("Enter address", "Ввести адрес", "Introducir dirección", "Saisir l’adresse", "Inserisci indirizzo", "输入地址")
    val manualHint: String get() = t("For example 192.168.1.50", "Например 192.168.1.50", "Por ejemplo, 192.168.1.50", "Par exemple 192.168.1.50", "Ad esempio 192.168.1.50", "例如 192.168.1.50")
    val enterCode: String get() = t("Code from the device", "Код с устройства", "Código del dispositivo", "Code de l’appareil", "Codice del dispositivo", "设备代码")
    val enterCodeHint: String get() = t("Enter the code shown on the other device in SyncFile.", "Введи код, который показан на другом устройстве в SyncFile.", "Introduce el código que muestra SyncFile en el otro dispositivo.", "Saisissez le code affiché par SyncFile sur l’autre appareil.", "Inserisci il codice mostrato da SyncFile sull’altro dispositivo.", "输入另一台设备上 SyncFile 显示的代码。")
    val wrongCode: String get() = t("Wrong code", "Неверный код", "Código incorrecto", "Code incorrect", "Codice errato", "代码错误")
    val locked: String get() = t("Too many wrong codes. Receiving on that device is now off — turn it on there and enter the new code.", "Слишком много неверных кодов. Приём на том устройстве выключен: включи его там и введи новый код.", "Demasiados códigos incorrectos. La recepción se ha desactivado en ese dispositivo: actívala allí e introduce el nuevo código.", "Trop de codes incorrects. La réception est désactivée sur cet appareil : réactivez-la et saisissez le nouveau code.", "Troppi codici errati. La ricezione su quel dispositivo è disattivata: riattivala e inserisci il nuovo codice.", "代码错误次数过多。该设备的接收已关闭：请在该设备上重新开启并输入新代码。")
    val alertTitle: String get() = t("SyncFile: receiving turned off", "SyncFile: приём выключен", "SyncFile: recepción desactivada", "SyncFile : réception désactivée", "SyncFile: ricezione disattivata", "SyncFile：接收已关闭")
    val noSpace: String get() = t("Not enough space on the device", "На устройстве не хватает места", "No hay espacio suficiente en el dispositivo", "Pas assez d’espace sur l’appareil", "Spazio insufficiente sul dispositivo", "设备空间不足")
    val cancel: String get() = t("Cancel", "Отмена", "Cancelar", "Annuler", "Annulla", "取消")
    val ok: String get() = t("OK", "OK", "OK", "OK", "OK", "确定")
    val stop: String get() = t("Stop", "Остановить", "Detener", "Arrêter", "Interrompi", "停止")
    val close: String get() = t("Close", "Закрыть", "Cerrar", "Fermer", "Chiudi", "关闭")
    val paired: String get() = t("paired", "привязан", "vinculado", "associé", "associato", "已配对")
    fun filesCount(n: Int): String = when (lang) {
        "ru" -> "$n " + when {
            n % 10 == 1 && n % 100 != 11 -> "файл"
            n % 10 in 2..4 && n % 100 !in 12..14 -> "файла"
            else -> "файлов"
        }
        "es" -> if (n == 1) "$n archivo" else "$n archivos"
        "fr" -> if (n <= 1) "$n fichier" else "$n fichiers"
        "it" -> "$n file"
        "zh" -> "$n 个文件"
        else -> if (n == 1) "$n file" else "$n files"
    }
    val stopped: String get() = t("Sending stopped", "Отправка остановлена", "Envío detenido", "Envoi arrêté", "Invio interrotto", "发送已停止")
    val portBusy: String get() = t("Port 8766 is used by another program.", "Порт 8766 занят другой программой.", "El puerto 8766 está ocupado por otro programa.", "Le port 8766 est utilisé par un autre programme.", "La porta 8766 è usata da un altro programma.", "端口 8766 被其他程序占用。")
    val firewall: String get() = t("If Windows asks about the firewall, allow access on private networks — otherwise the phone won’t see the computer.", "Если Windows спросит про брандмауэр, разреши доступ в частных сетях — иначе телефон не увидит компьютер.", "Si Windows pregunta por el firewall, permite el acceso en redes privadas; si no, el teléfono no verá el ordenador.", "Si Windows vous interroge sur le pare-feu, autorisez l’accès sur les réseaux privés, sinon le téléphone ne verra pas l’ordinateur.", "Se Windows chiede del firewall, consenti l’accesso sulle reti private, altrimenti il telefono non vedrà il computer.", "如果 Windows 询问防火墙，请允许在专用网络上访问，否则手机看不到这台电脑。")
    val autostart: String get() = t("Start with Windows", "Запускать вместе с Windows", "Iniciar con Windows", "Démarrer avec Windows", "Avvia con Windows", "随 Windows 启动")
    val autostartFailed: String get() = t("Windows did not let SyncFile change the startup setting.", "Windows не дал изменить автозагрузку.", "Windows no permitió cambiar el inicio automático.", "Windows n’a pas permis de modifier le démarrage automatique.", "Windows non ha consentito di modificare l’avvio automatico.", "Windows 不允许更改启动设置。")
    val langSystem: String get() = t("Same as system", "Как в системе", "El del sistema", "Celle du système", "Quella di sistema", "跟随系统")
    val checkUpdates: String get() = t("Check for updates", "Проверить обновления", "Buscar actualizaciones", "Rechercher des mises à jour", "Cerca aggiornamenti", "检查更新")
    val checking: String get() = t("Checking…", "Проверяю…", "Comprobando…", "Vérification…", "Controllo…", "正在检查…")
    val upToDate: String get() = t("This is the latest version", "Это последняя версия", "Es la última versión", "C’est la dernière version", "È l’ultima versione", "已是最新版本")
    val installing: String get() = t("Installing…", "Устанавливаю…", "Instalando…", "Installation…", "Installazione…", "正在安装…")
    fun alertText(from: String): String = t("Wrong code entered 3 times, last from ${from}. The code was changed. Turn receiving on yourself when you need it.", "Код 3 раза введён неверно, последний раз с ${from}. Код сменён. Включи приём сам, когда понадобится.", "Código incorrecto 3 veces, la última desde ${from}. El código ha cambiado. Activa la recepción cuando la necesites.", "Code incorrect saisi 3 fois, la dernière depuis ${from}. Le code a changé. Réactivez la réception quand vous en aurez besoin.", "Codice errato inserito 3 volte, l’ultima da ${from}. Il codice è cambiato. Riattiva la ricezione quando ti serve.", "代码输错 3 次，最后来自 ${from}。代码已更换。需要时请手动开启接收。")
    fun version(v: String): String = t("Version ${v}", "Версия ${v}", "Versión ${v}", "Version ${v}", "Versione ${v}", "版本 ${v}")
    fun updateTo(v: String): String = t("Update to ${v}", "Обновить до ${v}", "Actualizar a ${v}", "Mettre à jour vers ${v}", "Aggiorna a ${v}", "更新到 ${v}")
    fun updateAvailable(v: String): String = t("Version ${v} is available", "Доступна версия ${v}", "Versión ${v} disponible", "Version ${v} disponible", "Disponibile la versione ${v}", "新版本 ${v} 可用")
    fun downloading(p: Int): String = t("Downloading… ${p}%", "Скачиваю… ${p}%", "Descargando… ${p}%", "Téléchargement… ${p}%", "Download… ${p}%", "正在下载… ${p}%")
    fun updateFailed(msg: String): String = t("Couldn’t update: ${msg}", "Не удалось обновить: ${msg}", "No se pudo actualizar: ${msg}", "Mise à jour impossible : ${msg}", "Impossibile aggiornare: ${msg}", "更新失败：${msg}")
    fun sendingTo(name: String): String = t("Sending to ${name}", "Отправляю на ${name}", "Enviando a ${name}", "Envoi vers ${name}", "Invio a ${name}", "正在发送到 ${name}")
    fun sentTo(name: String, ok: Int, total: Int): String = t("Sent to ${name}: ${ok} of ${total}", "Отправлено на ${name}: ${ok} из ${total}", "Enviado a ${name}: ${ok} de ${total}", "Envoyé à ${name} : ${ok} sur ${total}", "Inviati a ${name}: ${ok} di ${total}", "已发送到 ${name}：${ok} / ${total}")
    fun errors(n: Int): String = t(", errors: ${n}", ", ошибок: ${n}", ", errores: ${n}", ", erreurs : ${n}", ", errori: ${n}", "，错误：${n}")
    fun from(device: String): String = t("from ${device}", "с ${device}", "de ${device}", "de ${device}", "da ${device}", "来自 ${device}")
    fun unreachable(msg: String): String = t("Couldn’t connect: ${msg}", "Не удалось подключиться: ${msg}", "No se pudo conectar: ${msg}", "Connexion impossible : ${msg}", "Impossibile connettersi: ${msg}", "无法连接：${msg}")
}
