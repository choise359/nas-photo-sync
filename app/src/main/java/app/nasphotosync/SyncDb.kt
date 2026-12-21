package app.nasphotosync

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Список уже скопированных файлов.
 * Если удалить фото с телефона, заново оно не скопируется.
 * NAS и телефон учитываются раздельно.
 */
class SyncDb(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "sync.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE synced (path TEXT PRIMARY KEY, name TEXT, size INTEGER, modified INTEGER, " +
                "copied_at INTEGER, uri TEXT)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE synced ADD COLUMN name TEXT")
            // В версии 1 ключом был путь на NAS: имя файла — его последняя часть.
            val paths = ArrayList<String>()
            db.rawQuery("SELECT path FROM synced", null).use { c -> while (c.moveToNext()) paths.add(c.getString(0)) }
            for (p in paths) {
                db.update("synced", ContentValues().apply { put("name", p.substringAfterLast('\\')) },
                    "path = ?", arrayOf(p))
            }
        }
    }

    fun copiedKeys(): HashSet<String> =
        readableDatabase.rawQuery("SELECT path FROM synced", null).use { c ->
            val set = HashSet<String>(c.count)
            while (c.moveToNext()) set.add(c.getString(0))
            set
        }

    /** Имя+размер файлов, скопированных с телефона-источника. */
    fun copiedPhoneNameSizes(): HashSet<String> =
        readableDatabase.rawQuery(
            "SELECT name, size FROM synced WHERE name IS NOT NULL AND path LIKE 'p8:%'", null
        ).use { c ->
            val set = HashSet<String>(c.count)
            while (c.moveToNext()) set.add(nameSizeKey(c.getString(0), c.getLong(1)))
            set
        }

    fun mark(f: RemoteFile, uri: String?) {
        writableDatabase.insertWithOnConflict(
            "synced", null,
            ContentValues().apply {
                put("path", f.key)
                put("name", f.name)
                put("size", f.size)
                put("modified", f.modified)
                put("copied_at", System.currentTimeMillis())
                put("uri", uri)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun count(): Long = DatabaseUtils.queryNumEntries(readableDatabase, "synced")

    fun clear() {
        writableDatabase.delete("synced", null, null)
    }

    companion object {
        fun nameSizeKey(name: String, size: Long) = name.lowercase() + "|" + size
    }
}
