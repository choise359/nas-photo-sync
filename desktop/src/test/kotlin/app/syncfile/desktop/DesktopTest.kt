package app.syncfile.desktop

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.*

class DesktopTest {
    companion object {
        init {
            // Отдельные настройки, чтобы не трогать настоящие
            System.setProperty("syncfile.dir", File.createTempFile("syncfile", "").apply { delete(); mkdirs() }.absolutePath)
        }
    }

    @Test fun codes() {
        repeat(500) {
            val c = Codes.generate()
            assertEquals(6, c.length)
            assertTrue(c.none { it in "0o1li" }, c)
        }
        assertEquals("k7m3xd", Codes.typed("K7M 3XD"))
        assertEquals("k7m3xd", Codes.typed("Л7Ь3ЧВ")) // те же клавиши в русской раскладке
    }

    @Test fun guardLocksAfterThreeAcrossDevices() {
        var from: String? = null
        val g = Guard({ "abc234" }, { listOf("111222") }, { from = it })
        repeat(5) { assertEquals(Guard.Result.BAD, g.check("a", "111222")) } // прежний код не считается
        repeat(5) { assertEquals(Guard.Result.BAD, g.check("a", null)) }
        assertEquals(Guard.Result.BAD, g.check("a", "x"))
        assertEquals(Guard.Result.OK, g.check("a", "ABC 234"))
        assertEquals(Guard.Result.BAD, g.check("a", "x"))
        assertEquals(Guard.Result.BAD, g.check("b", "y"))
        assertNull(from)
        assertEquals(Guard.Result.OK, g.check("d", "abc234")) // чужой верный код счёт не обнуляет
        assertEquals(Guard.Result.LOCKED, g.check("c", "z"))
        assertEquals("c", from)
        assertEquals(Guard.Result.LOCKED, g.check("a", "abc234"))
    }

    @Test fun versions() {
        assertTrue(Updater.isNewer("1.5.0", "1.4.9"))
        assertTrue(Updater.isNewer("1.10.0", "1.9.9"))
        assertFalse(Updater.isNewer("1.5.0", "1.5.0"))
        assertFalse(Updater.isNewer("1.4.3", "1.5"))
        val json = """{"body":"versionCode=9 versionName=1.6.0 · build x","assets":[{"name":"SyncFile.apk","size":1,"browser_download_url":"a"},{"name":"SyncFile-Windows.exe","size":7,"digest":"sha256:ab","browser_download_url":"u"}]}"""
        assertEquals(Updater.Update("1.6.0", "u", 7, "ab"), Updater.parse(json, "1.5.0"))
        assertNull(Updater.parse(json, "1.6.0"))
    }

    private fun status(path: String, code: String?): Int {
        val c = URL("http://127.0.0.1:${Proto.PORT}$path").openConnection() as HttpURLConnection
        code?.let { c.setRequestProperty("X-Token", it) }
        return try { c.responseCode } finally { c.disconnect() }
    }

    /** Настоящий сервер: приём файла, три неверных кода, выключение и включение вручную. */
    @Test fun receiverEndToEnd() {
        Receiver.start()
        assertNotNull(ReceiveState.listening.value)
        val code = Settings.code
        assertEquals(200, status("/check", code.uppercase()))
        val src = File.createTempFile("проверка, файл", ".bin").apply { writeBytes(ByteArray(300_000) { it.toByte() }) }
        Client.upload("127.0.0.1:${Proto.PORT}", code, src, {}, { false })
        val got = ReceiveState.recent.value.first().file
        assertContentEquals(src.readBytes(), got.readBytes())
        got.delete(); src.delete()

        assertEquals(401, status("/check", "wrong1"))
        assertEquals(401, status("/check", "wrong2"))
        assertEquals(403, status("/check", "wrong3"))
        Thread.sleep(6000)
        assertNull(ReceiveState.listening.value)
        assertFalse(Settings.receiveEnabled)
        assertEquals("127.0.0.1", ReceiveState.alert.value)
        assertNotEquals(code, Settings.code)
        assertFails { status("/info", null) }

        Receiver.start()
        assertNull(ReceiveState.alert.value)
        assertTrue(Settings.receiveEnabled)
        repeat(4) { assertEquals(401, status("/check", code)) } // прежний код не блокирует
        assertEquals(200, status("/check", Settings.code))
        Receiver.stop()
        assertFails { status("/info", null) }
    }

    /** Только в проверке на GitHub: ставит переданный установщик так же, как кнопка «Обновить». */
    @Test fun installUpdate() {
        val setup = System.getenv("SF_TEST_SETUP") ?: return
        System.setProperty("jpackage.app-path", System.getenv("SF_TEST_APP"))
        Updater.install(File(setup))
    }

    @Test fun autostart() {
        if (!isWindows) return
        val name = "SyncFileTest"
        val exe = "C:\\Users\\Андрей Т\\App Data\\SyncFile.exe"
        try {
            assertTrue(Autostart.set(true, exe, name))
            val out = ProcessBuilder("powershell", "-NoProfile", "-Command",
                "[Console]::OutputEncoding=[Text.Encoding]::UTF8; (Get-ItemProperty HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Run).$name")
                .start().inputStream.readBytes().toString(Charsets.UTF_8).trim()
            assertEquals("\"$exe\" --tray", out)
        } finally {
            assertTrue(Autostart.set(false, exe, name))
        }
        assertFalse(Autostart.isOn(name))
    }
}
