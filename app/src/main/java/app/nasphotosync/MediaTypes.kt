package app.nasphotosync

object MediaTypes {
    private val mimeByExt = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
        "png" to "image/png", "heic" to "image/heic", "heif" to "image/heif",
        "webp" to "image/webp", "gif" to "image/gif", "dng" to "image/x-adobe-dng",
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime",
        "3gp" to "video/3gpp", "mkv" to "video/x-matroska", "webm" to "video/webm",
    )

    private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()

    fun isMedia(name: String) = ext(name) in mimeByExt
    fun mime(name: String) = mimeByExt[ext(name)] ?: "application/octet-stream"

    /** MIME любого файла (не только фото и видео). */
    fun mimeAny(name: String): String = mimeByExt[ext(name)]
        ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext(name))
        ?: "application/octet-stream"
    fun isVideo(name: String) = mime(name).startsWith("video/")
}
