package com.tjshea.vault

import android.webkit.MimeTypeMap
import com.tjshea.vault.core.Entry
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** What a file is, from its name: picks the icon, the colour and whether it gets a picture. */
enum class Kind(val icon: Int, val color: Int) {
    FOLDER(R.drawable.ic_folder, R.color.folder),
    IMAGE(R.drawable.ic_image, R.color.t_image),
    VIDEO(R.drawable.ic_movie, R.color.t_video),
    AUDIO(R.drawable.ic_music, R.color.t_audio),
    DOC(R.drawable.ic_doc, R.color.t_doc),
    ARCHIVE(R.drawable.ic_archive, R.color.t_archive),
    OTHER(R.drawable.ic_file, R.color.t_other),
}

object Files {
    private val docExt = setOf("pdf", "txt", "doc", "docx", "odt", "rtf", "xls", "xlsx", "ods", "csv", "ppt", "pptx", "odp", "epub", "md", "html", "htm", "json", "xml", "mobi", "azw3", "cbz", "cbr")
    private val archiveExt = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "apk")
    private val extraMime = mapOf(
        "mkv" to "video/x-matroska", "webm" to "video/webm", "m4v" to "video/mp4", "ts" to "video/mp2t",
        "flac" to "audio/flac", "opus" to "audio/ogg", "m4a" to "audio/mp4", "epub" to "application/epub+zip",
        "heic" to "image/heic", "webp" to "image/webp", "md" to "text/markdown", "srt" to "application/x-subrip",
    )

    /** More endings that stand for a kind of file, which Android's own list may not have. */
    private val otherExt = setOf(
        "apkm", "apks", "xapk", "ovpn", "kdb", "kdbx", "db", "db3", "sqlite", "sqlite3", "gpx", "kml", "kmz", "fit", "tcx",
        "ass", "ssa", "sub", "idx", "m3u", "m3u8", "pls", "xspf", "cue", "mid", "midi", "xm", "s3m",
        "cb7", "cbt", "azw", "prc", "pdb", "lit", "lrf", "xps", "oxps", "fb2", "djvu",
        "docm", "dotx", "xlsm", "xlsb", "pptm", "ppsx", "potx", "vsd", "vsdx", "pages", "numbers", "key", "msg", "eml", "pub", "tex",
        "iso", "img", "bin", "chd", "cso", "nes", "sfc", "smc", "gb", "gbc", "gba", "nds", "3ds", "n64", "z64",
        "zst", "lz4", "lzma", "cab", "arj", "lzh", "jar", "obb", "torrent",
        "dwg", "dxf", "step", "stp", "iges", "igs", "stl", "obj", "3mf", "gcode",
        "psd", "ai", "eps", "svg", "ttf", "otf", "vcf", "ics", "pem", "crt", "cer", "p12", "pfx", "gpg", "pgp", "asc", "sig",
    )

    fun ext(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0 || dot == name.length - 1) "" else name.substring(dot + 1).lowercase(Locale.ROOT)
    }

    /** The ending of [name] when it is one that stands for a kind of file; "" for anything else ("Dr. Smith results" has none). */
    fun knownExt(name: String): String {
        val e = ext(name)
        val known = e.length <= 8 && e.all { it in 'a'..'z' || it in '0'..'9' } &&
            (e in docExt || e in archiveExt || e in extraMime || e in otherExt || DefaultApps.knows(e) || ViewerActivity.knowsText(e) || MimeTypeMap.getSingleton().hasExtension(e))
        return if (known) e else ""
    }

    fun mime(name: String): String {
        val e = ext(name)
        if (e.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(e) ?: extraMime[e] ?: "application/octet-stream"
    }

    fun kind(e: Entry): Kind = if (e.isDir) Kind.FOLDER else kind(e.name)

    fun kind(name: String): Kind {
        val m = mime(name)
        val x = ext(name)
        return when {
            m.startsWith("image/") -> Kind.IMAGE
            m.startsWith("video/") -> Kind.VIDEO
            m.startsWith("audio/") -> Kind.AUDIO
            x in archiveExt -> Kind.ARCHIVE
            x in docExt || m.startsWith("text/") -> Kind.DOC
            else -> Kind.OTHER
        }
    }

    fun size(b: Long): String {
        if (b < 1024) return "$b B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = b / 1024.0
        var i = 0
        while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
        return if (v >= 100) String.format(Locale.US, "%.0f %s", v, units[i]) else String.format(Locale.US, "%.1f %s", v, units[i])
    }

    private val dateFmt: DateFormat = DateFormat.getDateInstance(DateFormat.MEDIUM)
    fun date(ms: Long): String = if (ms <= 0) "" else dateFmt.format(Date(ms))

    /** Name order the way people expect: "Episode 2" before "Episode 10", case ignored. */
    val natural: Comparator<String> = Comparator { a, b ->
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ie = i; while (ie < a.length && a[ie].isDigit()) ie++
                var je = j; while (je < b.length && b[je].isDigit()) je++
                val na = a.substring(i, ie).trimStart('0')
                val nb = b.substring(j, je).trimStart('0')
                if (na.length != nb.length) return@Comparator na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return@Comparator c
                i = ie; j = je
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return@Comparator c
                i++; j++
            }
        }
        (a.length - i) - (b.length - j)
    }

    fun sorted(list: List<Entry>, sort: Int): List<Entry> {
        val byName = Comparator<Entry> { x, y -> natural.compare(x.name, y.name) }
        val c: Comparator<Entry> = when (sort) {
            Settings.SORT_NAME_DESC -> byName.reversed()
            Settings.SORT_NEW -> compareByDescending<Entry> { it.modified }.then(byName)
            Settings.SORT_OLD -> compareBy<Entry> { it.modified }.then(byName)
            Settings.SORT_BIG -> compareByDescending<Entry> { it.size }.then(byName)
            Settings.SORT_SMALL -> compareBy<Entry> { it.size }.then(byName)
            Settings.SORT_TYPE -> compareBy<Entry> { ext(it.name) }.then(byName)
            else -> byName
        }
        // Folders first, always, like a file manager.
        return list.sortedWith(compareBy<Entry> { !it.isDir }.then(c))
    }
}
