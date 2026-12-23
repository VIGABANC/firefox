package org.mozilla.fenix.mediasaver

import android.content.Context
import android.os.Build
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.Toast
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import mozilla.components.browser.state.selector.selectedTab
import mozilla.components.browser.state.store.BrowserStore
import mozilla.components.concept.engine.EngineSession
import mozilla.components.concept.engine.webextension.MessageHandler
import mozilla.components.concept.engine.webextension.WebExtension
import mozilla.components.lib.state.ext.flowScoped
import org.json.JSONArray
import org.json.JSONObject

/** Ephemeral discovery. Only the built-in top-document script gets the media channel. */
internal object MediaProbe {
    private class Page(val session: EngineSession, val url: String, var loading: Boolean) {
        val nonce = UUID.randomUUID().toString()
        var items = JSONArray()
        var version = 0
    }

    private val pages = mutableMapOf<String, Page>()
    private val changes = MutableStateFlow(0L)
    private var failed = false

    fun unavailable() {
        failed = true
        changes.value++
    }

    fun install(store: BrowserStore, extension: WebExtension) {
        store.flowScoped(dispatcher = Dispatchers.Main) { flow ->
            flow.collect { state ->
                val normal = state.tabs.filterNot { it.content.private }
                pages.keys.retainAll(normal.map { it.id }.toSet())
                normal.forEach { tab ->
                    val session = tab.engineState.engineSession
                    val url = tab.content.url
                    if (session == null || !url.startsWith("https://")) {
                        pages.remove(tab.id)
                        return@forEach
                    }
                    val old = pages[tab.id]
                    if (old == null || old.session !== session || old.url != url ||
                        (!old.loading && tab.content.loading)) {
                        pages[tab.id] = Page(session, url, tab.content.loading)
                    } else {
                        old.loading = tab.content.loading
                    }
                    if (!extension.hasContentMessageHandler(session, "media")) {
                        extension.registerContentMessageHandler(session, "media", Receiver(store, tab.id))
                    }
                }
                changes.value++
            }
        }
    }

    private class Receiver(val store: BrowserStore, val id: String) : MessageHandler {
        override fun onMessage(message: Any, source: EngineSession?): Any? {
            val m = message as? JSONObject ?: return null
            val page = pages[id] ?: return null
            val tab = store.state.tabs.firstOrNull { it.id == id } ?: return null
            if (tab.content.private || source !== page.session || source !== tab.engineState.engineSession ||
                tab.content.url != page.url || page.url != m.optString("page")) return null
            if (m.optBoolean("hello")) return page.nonce
            if (page.nonce != m.optString("token") || m.toString().length > 16384) return null
            val items = m.optJSONArray("items") ?: return null
            if (items.length() > 30) return null
            val authority = Uri.parse(page.url).authority ?: return null
            for (i in 0 until items.length()) {
                val formats = items.optJSONObject(i)?.optJSONArray("formats") ?: return null
                if (formats.length() !in 1..8) return null
                for (j in 0 until formats.length()) {
                    val media = Uri.parse(formats.optJSONObject(j)?.optString("url") ?: return null)
                    if (media.scheme != "https" || media.userInfo != null ||
                        !authority.equals(media.authority, ignoreCase = true)) return null
                }
            }
            if (page.items.toString() != items.toString()) {
                page.items = items
                page.version++
                changes.value++
            }
            return true
        }
    }

    fun attach(container: CoordinatorLayout, owner: LifecycleOwner, store: BrowserStore) {
        val ctx = container.context
        val density = ctx.resources.displayMetrics.density
        val button = Button(ctx).apply {
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(8, 86, 190))
            elevation = 10 * density
        }
        val params = CoordinatorLayout.LayoutParams(-2, (56 * density).toInt()).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            marginEnd = (12 * density).toInt()
            bottomMargin = (116 * density).toInt()
        }
        container.addView(button, params)
        owner.lifecycleScope.launch {
            changes.collect {
                val tab = store.state.selectedTab
                val page = tab?.let { pages[it.id] }
                button.visibility = if (tab == null || tab.content.private || tab.content.fullScreen ||
                    !tab.content.url.startsWith("https://")) View.GONE else View.VISIBLE
                val label = if (failed) "Scan unavailable" else "Save " + (page?.items?.length() ?: 0)
                if (button.text.toString() != label) button.text = label
                button.isEnabled = tab != null && !tab.content.loading
            }
        }
        button.setOnClickListener {
            val tab = store.state.selectedTab ?: return@setOnClickListener
            val page = pages[tab.id]
            if (tab.content.private || tab.content.loading) return@setOnClickListener
            if (page == null || page.items.length() == 0) {
                userProvidedLink(ctx)
                return@setOnClickListener
            }
            val revision = page.version
            review(ctx, page.items, "${tab.id}:${page.nonce}:$revision") {
                val now = store.state.selectedTab
                now != null && now.id == tab.id && !now.content.private &&
                    !now.content.loading && now.content.url == page.url &&
                    now.engineState.engineSession === page.session &&
                    pages[now.id] === page && page.version == revision
            }
        }
        button.setOnLongClickListener {
            val jobs = SaveLedger(ctx).use { it.recent() }
            android.app.AlertDialog.Builder(ctx)
                .setTitle("MediaSaver queue and files")
                .setItems(jobs.map { "${it.state} · ${it.bytes / 1_048_576} MB" }.toTypedArray()) { _, index ->
                    jobs[index].output?.let { output ->
                        val uri = Uri.parse(output)
                        val open = android.content.Intent(android.content.Intent.ACTION_VIEW)
                            .setDataAndType(uri, ctx.contentResolver.getType(uri) ?: "*/*")
                            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        try { ctx.startActivity(open) } catch (_: RuntimeException) {
                            Toast.makeText(ctx, "No player available", Toast.LENGTH_SHORT).show()
                        }
                    }
                }.setPositiveButton("Close", null).show()
            true
        }
    }

    private fun userProvidedLink(ctx: Context) {
        val input = android.widget.EditText(ctx).apply {
            hint = "https://publisher.example/video.mp4"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        android.app.AlertDialog.Builder(ctx)
            .setTitle("No supported main media")
            .setMessage("You can review a direct file link you provide. It will not be labeled official.")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Review link") { _, _ ->
                val raw = input.text.toString().trim()
                val uri = Uri.parse(raw)
                val direct = uri.scheme == "https" && uri.userInfo == null && uri.host != null &&
                    (uri.port == -1 || uri.port == 443) && raw.length <= 2048 &&
                    Regex("\\.(mp4|m4a|mp3|webm)$", RegexOption.IGNORE_CASE).containsMatchIn(uri.path.orEmpty())
                if (!direct || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    Toast.makeText(ctx, "Use a direct HTTPS media link on Android 10+", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                android.app.AlertDialog.Builder(ctx)
                    .setTitle("Save user-provided file?")
                    .setMessage("This link has no verified publisher page. Save only media you have permission to download.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Save") { _, _ ->
                        val intent = android.content.Intent(ctx, MediaTransferService::class.java)
                            .putStringArrayListExtra("urls", arrayListOf(raw))
                            .putExtra("batch", UUID.nameUUIDFromBytes(raw.toByteArray(Charsets.UTF_8)).toString())
                        try {
                            androidx.core.content.ContextCompat.startForegroundService(ctx, intent)
                        } catch (_: RuntimeException) {
                            Toast.makeText(ctx, "Unable to start download", Toast.LENGTH_LONG).show()
                        }
                    }.show()
            }.show()
    }

    private fun review(ctx: Context, items: JSONArray, batchSeed: String, valid: () -> Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(ctx, "Saving requires Android 10 or newer", Toast.LENGTH_LONG).show()
            return
        }
        val rows = ArrayList<Pair<String, List<Pair<String, String>>>>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val formats = item.optJSONArray("formats") ?: continue
            val choices = ArrayList<Pair<String, String>>()
            for (j in 0 until formats.length()) {
                val format = formats.optJSONObject(j) ?: continue
                val url = format.optString("url")
                val path = Uri.parse(url).path.orEmpty()
                if (url.startsWith("https://") && Regex("\\.(mp4|m4a|mp3|webm)$", RegexOption.IGNORE_CASE).containsMatchIn(path)) {
                    choices.add(format.optString("label") to url)
                }
            }
            if (choices.isNotEmpty()) rows.add(item.optString("title") to choices)
        }
        if (rows.isEmpty()) {
            Toast.makeText(ctx, "No supported direct files on this page", Toast.LENGTH_LONG).show()
            return
        }
        val chosen = BooleanArray(rows.size)
        val formats = IntArray(rows.size)
        val list = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(24, 8, 24, 8)
        }
        val boxes = ArrayList<android.widget.CheckBox>()
        list.addView(Button(ctx).apply {
            isAllCaps = false
            text = "Select all eligible"
            setOnClickListener { boxes.forEach { it.isChecked = true } }
        })
        list.addView(Button(ctx).apply {
            isAllCaps = false
            text = "Clear"
            setOnClickListener { boxes.forEach { it.isChecked = false } }
        })
        rows.forEachIndexed { index, row ->
            val check = android.widget.CheckBox(ctx).apply {
                text = row.first
                setOnCheckedChangeListener { _, checked -> chosen[index] = checked }
            }
            boxes.add(check)
            list.addView(check)
            val format = Button(ctx).apply {
                isAllCaps = false
                text = row.second[0].first
                setOnClickListener {
                    android.app.AlertDialog.Builder(ctx)
                        .setTitle(row.first)
                        .setSingleChoiceItems(row.second.map { it.first }.toTypedArray(), formats[index]) { dialog, selected ->
                            formats[index] = selected
                            text = row.second[selected].first
                            dialog.dismiss()
                        }.show()
                }
            }
            list.addView(format)
        }
        val scroll = android.widget.ScrollView(ctx).apply { addView(list) }
        android.app.AlertDialog.Builder(ctx)
            .setTitle("Select media")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Review") { _, _ ->
                if (!valid()) {
                    Toast.makeText(ctx, "Page changed. Select again.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val urls = rows.indices.filter { chosen[it] }.map { rows[it].second[formats[it]].second }
                if (urls.isEmpty()) {
                    Toast.makeText(ctx, "Select a format", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                android.app.AlertDialog.Builder(ctx)
                    .setTitle("Save " + urls.size + " files?")
                    .setMessage("Save media you have permission to download. Files will appear in Downloads / MediaSaver.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Save") { _, _ ->
                        if (!valid()) {
                            Toast.makeText(ctx, "Page changed. Select again.", Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }
                        val intent = android.content.Intent(ctx, MediaTransferService::class.java)
                            .putStringArrayListExtra("urls", ArrayList(urls))
                            .putExtra("batch", UUID.nameUUIDFromBytes(
                                (batchSeed + urls.joinToString("\u0000")).toByteArray(Charsets.UTF_8),
                            ).toString())
                        try {
                            androidx.core.content.ContextCompat.startForegroundService(ctx, intent)
                        } catch (_: RuntimeException) {
                            Toast.makeText(ctx, "Unable to start download", Toast.LENGTH_LONG).show()
                        }
                    }.show()
            }.show()
    }

}
