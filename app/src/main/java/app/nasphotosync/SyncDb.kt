package app.nasphotosync

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Список уже скопированных файлов (по пути на NAS).
 * Если удалить фото с телефона, заново оно не скопируется.
 */
class SyncDb(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "sync.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE synced (path TEXT PRIMARY KEY, size INTEGER, modified INTEGER, " +
                "copied_at INTEGER, uri TEXT)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun copiedPaths(): HashSet<String> =
        readableDatabase.rawQuery("SELECT path FROM synced", null).use { c ->
            val set = HashSet<String>(c.count)
            while (c.moveToNext()) set.add(c.getString(0))
            set
        }

    fun mark(f: RemoteFile, uri: String?) {
        writableDatabase.insertWithOnConflict(
            "synced", null,
            ContentValues().apply {
                put("path", f.path)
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
}
