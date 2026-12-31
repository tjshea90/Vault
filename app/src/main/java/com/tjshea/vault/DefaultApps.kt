package com.tjshea.vault

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.TextView
import com.tjshea.vault.core.Entry

/**
 * Which app opens which files. Tj picks one per kind of file (Settings, Default apps): Vault's own viewer, another
 * app, or being asked each time. Nothing picked means Vault's usual way: its own viewer for what it can show, and
 * Android's choice for the rest.
 */
object DefaultApps {
    /**
     * A kind of file with one choice. [types] are the types an app is looked up by, each with an ending of that kind (some
     * apps go by the ending); [own] is true when Vault has a viewer for it. [look] is true for what is only looked at or
     * listened to: that app's screen is left out of the recent apps (see [intentFor]). [edit] is true for what the other app may
     * change and save back; films, music and books stay read only.
     */
    enum class Group(val label: String, val icon: Int, val own: Boolean, val look: Boolean, val edit: Boolean, vararg val types: Pair<String, String>) {
        VIDEO("Videos", R.drawable.ic_movie, true, true, false, "video/*" to "mp4", "video/mp4" to "mp4", "video/x-matroska" to "mkv"),
        AUDIO("Music and sound", R.drawable.ic_music, true, true, false, "audio/*" to "mp3", "audio/mpeg" to "mp3"),
        IMAGE("Pictures", R.drawable.ic_image, true, true, true, "image/*" to "jpg", "image/jpeg" to "jpg"),
        PDF("PDF files", R.drawable.ic_doc, true, true, true, "application/pdf" to "pdf"),
        TEXT("Text files", R.drawable.ic_doc, true, false, true, "text/plain" to "txt"),
        OFFICE("Word, Excel and slides", R.drawable.ic_doc, false, false, true,
            "application/msword" to "doc", "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
            "application/vnd.ms-excel" to "xls", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
            "application/vnd.ms-powerpoint" to "ppt", "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
            "application/vnd.oasis.opendocument.text" to "odt", "application/rtf" to "rtf"),
        BOOK("E-books and comics", R.drawable.ic_doc, false, true, false, "application/epub+zip" to "epub", "application/x-mobipocket-ebook" to "mobi",
            "application/x-cbz" to "cbz", "application/vnd.comicbook+zip" to "cbz", "application/x-cbr" to "cbr", "application/vnd.comicbook-rar" to "cbr"),
        ARCHIVE("Zip and other archives", R.drawable.ic_archive, false, false, true, "application/zip" to "zip", "application/x-7z-compressed" to "7z",
            "application/rar" to "rar", "application/x-rar-compressed" to "rar"),
        OTHER("All other files", R.drawable.ic_file, false, false, true, "application/octet-stream" to "bin"),
    }

    /** What is kept in the settings for "ask me each time"; an app is kept as its component. */
    private const val ASK = "ask"

    private val office = setOf("doc", "docx", "odt", "rtf", "xls", "xlsx", "ods", "ppt", "pptx", "odp")
    private val book = setOf("epub", "mobi", "azw3", "cbz", "cbr", "fb2", "djvu")

    /** Films and sound that Android's own list of endings does not know (it takes them for unknown files). */
    private val film = setOf("vob", "divx", "xvid", "rmvb", "rm", "ogm", "tp", "trp", "amv", "mxf", "m2v", "f4v", "m2t", "m2ts", "mts", "mp4v", "mpv", "flv", "wmv", "asf", "3g2")
    private val sound = setOf("ape", "wv", "mka", "tta", "dsf", "dff", "mpc", "ac3", "dts", "opus")

    /** True when [ext] is an ending this file goes by. */
    fun knows(ext: String): Boolean = ext in film || ext in sound || ext in office || ext in book

    /** The type another app is asked by to open [name]. */
    private fun typeOf(name: String): String {
        val m = Files.mime(name)
        if (m != "application/octet-stream") return m
        val x = Files.ext(name)
        return if (x in film) "video/*" else if (x in sound) "audio/*" else m
    }

    fun groupOf(name: String): Group {
        val m = typeOf(name)
        val x = Files.ext(name)
        return when {
            m.startsWith("image/") && x != "djvu" -> Group.IMAGE
            m.startsWith("video/") -> Group.VIDEO
            m.startsWith("audio/") -> Group.AUDIO
            x == "pdf" -> Group.PDF
            x in office -> Group.OFFICE
            x in book -> Group.BOOK
            ViewerActivity.modeOf(name) == ViewerActivity.Companion.Mode.TEXT -> Group.TEXT
            Files.kind(name) == Kind.ARCHIVE && x != "apk" -> Group.ARCHIVE
            else -> Group.OTHER
        }
    }

    // ------------------------------------------------------------ opening a file

    /** Opens [e] the way Tj chose for its kind. [siblings]: the files around it, for the viewer's swipe to the next. */
    fun open(a: Activity, e: Entry, siblings: List<String>) {
        val g = groupOf(e.name)
        when (val choice = VaultApp.app.settings.opener(g.name)) {
            null -> usual(a, e, siblings)
            ASK -> ask(a, e)
            else -> if (!openIn(a, e, g, choice)) {
                val app = VaultApp.app.settings.openerName(g.name)
                a.toast(if (installed(a, choice)) "$app does not open this file" else "$app is not on this device any more")
                usual(a, e, siblings)
            }
        }
    }

    /** Vault's own viewer when it has one for [e], else whatever Android opens it with. */
    private fun usual(a: Activity, e: Entry, siblings: List<String>) {
        if (ViewerActivity.modeOf(e.name) != null) a.startActivity(ViewerActivity.intent(a, e.path, siblings))
        else intentFor(e, typeOf(e.name))?.let { launch(a, if (groupOf(e.name).look && asks(a, it)) list(e, it) else it, e) }
    }

    /**
     * True when Android would show its own list for [i] (what it answers with is none of the apps that open it). That list
     * drops the wish to stay out of the recent apps; the one of "Open with" keeps it.
     */
    private fun asks(a: Activity, i: Intent): Boolean = runCatching {
        val r = a.packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return false
        a.packageManager.queryIntentActivities(i, PackageManager.MATCH_DEFAULT_ONLY).none { it.activityInfo.packageName == r.packageName && it.activityInfo.name == r.name }
    }.getOrDefault(false)

    /** "Open with": Android's list of the apps that open [e]. */
    fun ask(a: Activity, e: Entry) {
        intentFor(e, typeOf(e.name))?.let { launch(a, list(e, it), e) }
    }

    /**
     * Android's list for [view], with the apps that say they edit such a file beside those that show it. An app with one screen for both
     * is listed once, with the first of the two: for pictures and PDFs that is the one that edits (it keeps its card, see [intentFor]).
     */
    private fun list(e: Entry, view: Intent): Intent {
        val g = groupOf(e.name)
        val edit = if (g.edit) intentFor(e, view.type!!, edit = true) else null
        if (edit == null) return Intent.createChooser(view, "Open with")
        val (first, second) = if (g.look) edit to view else view to edit
        return Intent.createChooser(first, "Open with").putExtra(Intent.EXTRA_ALTERNATE_INTENTS, arrayOf(second))
    }

    /**
     * To open [e] in another app: by an address and a name that say nothing about it, and in a task of its own. Where the kind of file
     * allows it, that app may save it back ([Edits]); [edit] asks for its screen to change it.
     * For what is only looked at or listened to, Android leaves that task out of the recent apps, where its picture
     * would show the file; a new task also when that app is open already, else the file would show on that app's own card
     * (seen with VLC on Android 10). Not for documents and the like, nor for a screen to change a picture or a PDF: Android closes
     * such a task once Tj goes on to other apps, and what was typed or drawn there would be lost with it.
     */
    private fun intentFor(e: Entry, type: String, edit: Boolean = false): Intent? {
        val v = VaultApp.app.vault ?: return null
        val g = groupOf(e.name)
        val address = VaultProvider.addressFor(v, e, g.edit)
        return Intent(if (edit) Intent.ACTION_EDIT else Intent.ACTION_VIEW).setDataAndType(address, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            .addFlags(if (g.edit) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            .addFlags(if (g.look && !edit) Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or Intent.FLAG_ACTIVITY_MULTIPLE_TASK else 0)
            // Without this, apps that change pictures (Fossify Paint, for one) ask where to save, and the picture ends up outside Vault.
            .apply { if (edit && g == Group.IMAGE) putExtra(MediaStore.EXTRA_OUTPUT, address) }
    }

    private fun launch(a: Activity, i: Intent, e: Entry) {
        VaultApp.app.externalLaunch = true
        try {
            a.startActivity(i)
        } catch (x: ActivityNotFoundException) {
            VaultApp.app.externalLaunch = false
            val ext = Files.ext(e.name)
            Ui.message(a, "No app to open it", if (ext.isEmpty()) "No app on this tablet opens this file." else "No app on this tablet opens .$ext files. Install one (for example a video player or a PDF reader) and try again.")
        }
    }

    /** Opens [e] in the app [choice]; false when that app is gone or does not take this kind of file. */
    private fun openIn(a: Activity, e: Entry, g: Group, choice: String): Boolean {
        val c = ComponentName.unflattenFromString(choice) ?: return false
        // The file's own type first; an app that does not know it (an odd kind of video, or of plain text) gets the general
        // one. Never for documents, books and archives: there another type means another kind of file.
        val general = g.types[0].first.takeIf { it.endsWith("*") || g == Group.TEXT || g == Group.OTHER }
        val x = Files.knownExt(e.name)
        val type = listOfNotNull(typeOf(e.name), general).firstOrNull { takes(a, c, it, x) } ?: return false
        // To look at it, also where that screen can edit (it may save all the same): only "Open with" asks for a screen to change a picture or a PDF.
        val i = intentFor(e, type)?.setComponent(c) ?: return true
        VaultApp.app.externalLaunch = true
        return try {
            a.startActivity(i)
            true
        } catch (x: Exception) { // gone since the check (ActivityNotFound), or not open to other apps (Security)
            VaultApp.app.externalLaunch = false
            false
        }
    }

    // ------------------------------------------------------------ the apps on this device

    private class App(val component: String, val name: String, val icon: Drawable?)

    /** To look apps up by: an address like the ones [VaultProvider.addressFor] makes, with the ending [ext]. */
    private fun view(type: String, ext: String) = Intent(Intent.ACTION_VIEW)
        .setDataAndType(Uri.parse("content://${VaultProvider.AUTHORITY}/document/o%3A0" + if (ext.isEmpty()) "" else ".$ext"), type)

    private fun takes(a: Activity, c: ComponentName, type: String, ext: String): Boolean = runCatching {
        a.packageManager.queryIntentActivities(view(type, ext).setPackage(c.packageName), 0).any { it.activityInfo.name == c.className }
    }.getOrDefault(false)

    private fun installed(a: Activity, choice: String): Boolean = runCatching {
        a.packageManager.getActivityInfo(ComponentName.unflattenFromString(choice)!!, 0).applicationInfo.enabled
    }.getOrDefault(false)

    /** The apps that open files of [g], by name. Slow (it reads their names and icons): call off the main thread. */
    private fun appsFor(a: Activity, g: Group): List<App> {
        val pm = a.packageManager
        val seen = LinkedHashMap<String, App>()
        for ((t, x) in g.types) for (r in runCatching { pm.queryIntentActivities(view(t, x), PackageManager.MATCH_DEFAULT_ONLY) }.getOrDefault(emptyList())) {
            val ai = r.activityInfo
            if (!ai.exported || ai.packageName == a.packageName || (ai.permission != null && a.checkSelfPermission(ai.permission) != PackageManager.PERMISSION_GRANTED)) continue
            val c = ComponentName(ai.packageName, ai.name).flattenToShortString()
            if (c !in seen) seen[c] = App(c, r.loadLabel(pm).toString(), runCatching { r.loadIcon(pm) }.getOrNull())
        }
        return seen.values.sortedBy { it.name.lowercase() }
    }

    // ------------------------------------------------------------ the settings screens

    private class Row(val title: String, val info: String, val icon: Drawable?, val on: Boolean = false)

    private class Rows(private val a: Activity, private val rows: List<Row>) : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(p: Int) = rows[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
            val v = convert ?: a.layoutInflater.inflate(R.layout.row_app, parent, false)
            val r = rows[p]
            v.findViewById<ImageView>(R.id.icon).setImageDrawable(r.icon)
            v.findViewById<TextView>(R.id.name).text = r.title
            v.findViewById<TextView>(R.id.info).apply { text = r.info; visibility = if (r.info.isEmpty()) View.GONE else View.VISIBLE }
            v.findViewById<View>(R.id.tick).visibility = if (r.on) View.VISIBLE else View.INVISIBLE
            v.contentDescription = listOf(r.title, r.info, if (r.on) "chosen" else "").filter { it.isNotEmpty() }.joinToString(", ")
            return v
        }
    }

    private fun tinted(a: Activity, icon: Int): Drawable? = a.getDrawable(icon)?.mutate()?.apply { setTint(a.getColor(R.color.text2)) }

    private fun usualName(g: Group) = if (g.own) "Vault's own viewer" else "Let Android decide"

    /** Runs [work] off the main thread, then [show] with its answer, if the vault is still open and [a] still there. */
    private fun <T> later(a: Activity, work: () -> T, show: (T) -> Unit) {
        val app = VaultApp.app
        val v = app.vault ?: return
        app.io.execute {
            val r = work()
            app.main.post { if (app.vault === v && !a.isFinishing) show(r) }
        }
    }

    /** Settings, Default apps: each kind of file and what opens it. */
    fun settings(a: Activity) {
        val s = VaultApp.app.settings
        later(a, {
            Group.values().map { g ->
                val c = s.opener(g.name)
                val gone = c != null && c != ASK && !installed(a, c)
                val icon = if (c == null || c == ASK || gone) null else runCatching { a.packageManager.getActivityIcon(ComponentName.unflattenFromString(c)!!) }.getOrNull()
                Row(g.label, when { c == null -> usualName(g); c == ASK -> "Ask me each time"; gone -> "${s.openerName(g.name)} (not installed)"; else -> s.openerName(g.name) }, icon ?: tinted(a, g.icon))
            }
        }) { rows ->
            Ui.dialog(a).setTitle("Default apps")
                .setAdapter(Rows(a, rows)) { _, w -> choose(a, Group.values()[w]) }
                .setPositiveButton("Done", null)
                .setNeutralButton("Reset all") { _, _ -> for (g in Group.values()) s.setOpener(g.name, null, null); settings(a) }
                .show()
        }
    }

    private fun choose(a: Activity, g: Group) {
        val s = VaultApp.app.settings
        val now = s.opener(g.name)
        later(a, { appsFor(a, g) }) { apps ->
            val rows = ArrayList<Row>()
            rows.add(Row(usualName(g), if (g.own) "Nothing leaves Vault" else "It asks, or uses the app you set in Android", tinted(a, R.drawable.ic_lock).takeIf { g.own } ?: tinted(a, g.icon), now == null))
            rows.add(Row("Ask me each time", "", tinted(a, R.drawable.ic_more), now == ASK))
            for (x in apps) rows.add(Row(x.name, "", x.icon ?: tinted(a, g.icon), now == x.component))
            Ui.dialog(a).setTitle("${g.label} open with")
                .setAdapter(Rows(a, rows)) { _, w ->
                    when (w) {
                        0 -> s.setOpener(g.name, null, null)
                        1 -> s.setOpener(g.name, ASK, null)
                        else -> apps[w - 2].let { s.setOpener(g.name, it.component, it.name) }
                    }
                    settings(a)
                }
                .setNegativeButton("Back") { _, _ -> settings(a) }
                .show()
        }
    }
}
