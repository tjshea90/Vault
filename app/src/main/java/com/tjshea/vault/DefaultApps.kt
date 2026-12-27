package com.tjshea.vault

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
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
     * A kind of file with one choice. [types] are the types an app is looked up by (the first also stands in when an
     * app does not know a file's exact type); [own] is true when Vault has a viewer for it.
     */
    enum class Group(val label: String, val icon: Int, val own: Boolean, vararg val types: String) {
        VIDEO("Videos", R.drawable.ic_movie, true, "video/*", "video/mp4", "video/x-matroska"),
        AUDIO("Music and sound", R.drawable.ic_music, true, "audio/*", "audio/mpeg"),
        IMAGE("Pictures", R.drawable.ic_image, true, "image/*", "image/jpeg"),
        PDF("PDF files", R.drawable.ic_doc, true, "application/pdf"),
        TEXT("Text files", R.drawable.ic_doc, true, "text/plain"),
        OFFICE("Word, Excel and slides", R.drawable.ic_doc, false,
            "application/msword", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.ms-excel", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.ms-powerpoint", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.oasis.opendocument.text", "application/rtf"),
        BOOK("E-books and comics", R.drawable.ic_doc, false, "application/epub+zip", "application/x-mobipocket-ebook", "application/x-cbz", "application/vnd.comicbook+zip"),
        ARCHIVE("Zip and other archives", R.drawable.ic_archive, false, "application/zip", "application/x-7z-compressed", "application/rar", "application/x-rar-compressed"),
        OTHER("All other files", R.drawable.ic_file, false, "application/octet-stream"),
    }

    /** What is kept in the settings for "ask me each time"; an app is kept as its component. */
    private const val ASK = "ask"

    private val office = setOf("doc", "docx", "odt", "rtf", "xls", "xlsx", "ods", "ppt", "pptx", "odp")
    private val book = setOf("epub", "mobi", "azw3", "cbz", "cbr", "fb2", "djvu")

    fun groupOf(name: String): Group {
        val m = Files.mime(name)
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
        else intentFor(e, Files.mime(e.name))?.let { launch(a, it, e) }
    }

    /** "Open with": Android's list of the apps that open [e]. */
    fun ask(a: Activity, e: Entry) {
        intentFor(e, Files.mime(e.name))?.let { launch(a, Intent.createChooser(it, "Open with"), e) }
    }

    /**
     * To open [e] in another app: read only, by an address and a name that say nothing about it, in a task of its own
     * that Android leaves out of the recent apps (its picture there would show the file).
     */
    private fun intentFor(e: Entry, type: String): Intent? {
        val v = VaultApp.app.vault ?: return null
        return Intent(Intent.ACTION_VIEW).setDataAndType(VaultProvider.addressFor(v, e), type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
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
        // The file's own type first; an app that does not know it (an odd video type) gets the general one.
        val type = listOf(Files.mime(e.name), g.types[0]).firstOrNull { takes(a, c, it) } ?: return false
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

    /** An address like the ones [VaultProvider.addressFor] makes, only to look apps up by. */
    private val sample: Uri = Uri.parse("content://${VaultProvider.AUTHORITY}/document/o%3A0")

    private fun view(type: String) = Intent(Intent.ACTION_VIEW).setDataAndType(sample, type)

    private fun takes(a: Activity, c: ComponentName, type: String): Boolean = runCatching {
        a.packageManager.queryIntentActivities(view(type).setPackage(c.packageName), 0).any { it.activityInfo.name == c.className }
    }.getOrDefault(false)

    private fun installed(a: Activity, choice: String): Boolean = runCatching {
        a.packageManager.getActivityInfo(ComponentName.unflattenFromString(choice)!!, 0).applicationInfo.enabled
    }.getOrDefault(false)

    /** The apps that open files of [g], by name. Slow (it reads their names and icons): call off the main thread. */
    private fun appsFor(a: Activity, g: Group): List<App> {
        val pm = a.packageManager
        val seen = LinkedHashMap<String, App>()
        for (t in g.types) for (r in runCatching { pm.queryIntentActivities(view(t), PackageManager.MATCH_DEFAULT_ONLY) }.getOrDefault(emptyList())) {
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
            Ui.dialog(a).setTitle("Open ${g.label.replaceFirstChar { c -> if (g == Group.PDF) c else c.lowercaseChar() }} with")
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
