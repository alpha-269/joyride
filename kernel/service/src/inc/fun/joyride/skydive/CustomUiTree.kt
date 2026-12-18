package inc.`fun`.joyride.skydive

import android.content.pm.PackageManager
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.Locale

/** Compact accessibility snapshot for OpenAI-compatible and OpenRouter agents. */
internal object CustomUiTree {
    data class UiNode(
        val index: Int,
        val text: String,
        val desc: String,
        val hint: String,
        val id: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val focused: Boolean,
        val bounds: Rect,
    ) {
        val cx: Int get() = bounds.centerX()
        val cy: Int get() = bounds.centerY()
    }

    data class Snapshot(
        val appLabel: String,
        val packageName: String,
        val formatted: String,
        val nodes: List<UiNode>,
    )

    private const val MAX_NODES = 90
    private const val MAX_LABEL_LEN = 120

    fun capture(ax: SkydiveWindows, screen: Rect): Snapshot {
        val allWindows = ax.windows
        val focused = allWindows.firstOrNull { it.isFocused }
        val root = focused?.root
        val pkg = root?.packageName?.toString().orEmpty()
        if (focused == null || root == null || pkg == ax.packageName ||
            !navigationAllowed(focused.type, pkg, root)
        ) {
            // Fall back to any allowed visible application window (e.g. during IME transition).
            val fallback = allWindows.firstOrNull { w ->
                val r = w.root ?: return@firstOrNull false
                val p = r.packageName?.toString().orEmpty()
                p != ax.packageName && navigationAllowed(w.type, p, r) &&
                    w.type == AccessibilityWindowInfo.TYPE_APPLICATION
            }
            val fbRoot = fallback?.root ?: return Snapshot("", "", "(screen protected or unavailable)", emptyList())
            return extractFromRoot(ax, fbRoot, fbRoot.packageName?.toString().orEmpty(), screen)
        }
        return extractFromRoot(ax, root, pkg, screen)
    }

    private fun extractFromRoot(
        ax: SkydiveWindows,
        root: AccessibilityNodeInfo,
        pkg: String,
        screen: Rect,
    ): Snapshot {
        val nodes = mutableListOf<UiNode>()
        walk(root, screen, nodes)
        val appLabel = runCatching {
            val info = ax.packageManager.getApplicationInfo(pkg, 0)
            ax.packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(pkg)

        val formatted = buildString {
            for (n in nodes) {
                val flags = buildList {
                    if (n.clickable) add("click")
                    if (n.editable) add("edit")
                    if (n.scrollable) add("scroll")
                    if (n.focused) add("focus")
                }
                append("[").append(n.index).append("]")
                if (flags.isNotEmpty()) append(" ").append(flags.joinToString(","))
                if (n.text.isNotEmpty()) append(" text=\"").append(escape(n.text)).append('"')
                if (n.desc.isNotEmpty()) append(" desc=\"").append(escape(n.desc)).append('"')
                if (n.hint.isNotEmpty()) append(" hint=\"").append(escape(n.hint)).append('"')
                if (n.id.isNotEmpty()) append(" id=").append(n.id)
                append(" center=(").append(n.cx).append(',').append(n.cy).append(')')
                append('\n')
            }
        }.trimEnd()

        return Snapshot(
            appLabel = appLabel,
            packageName = pkg,
            formatted = formatted.ifEmpty { "(no labeled UI nodes)" },
            nodes = nodes,
        )
    }

    private fun walk(node: AccessibilityNodeInfo, screen: Rect, out: MutableList<UiNode>) {
        if (out.size >= MAX_NODES) return
        if (!node.isVisibleToUser) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.intersect(screen) && rect.width() > 0 && rect.height() > 0) {
            val sensitive = node.isPassword || SkydiveEditor.sensitive(node.inputType)
            val text = when {
                sensitive -> "[protected]"
                node.isShowingHintText -> ""
                else -> cleanText(node.text?.toString())
            }
            val desc = if (sensitive) "" else cleanText(node.contentDescription?.toString())
            val hint = if (sensitive) "" else cleanText(node.hintText?.toString())
            val fullId = node.viewIdResourceName.orEmpty()
            val shortId = fullId.substringAfter(":id/", fullId)
            val clickable = node.isClickable
            val editable = node.isEditable
            val scrollable = node.isScrollable
            val focused = node.isFocused
            val keep = text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() ||
                editable || scrollable || (clickable && (shortId.isNotEmpty() || node.childCount == 0))
            if (keep) {
                out.add(
                    UiNode(
                        index = out.size + 1,
                        text = text,
                        desc = desc,
                        hint = hint,
                        id = shortId,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        focused = focused,
                        bounds = rect,
                    ),
                )
            }
        }

        for (i in 0 until node.childCount) {
            if (out.size >= MAX_NODES) break
            node.getChild(i)?.let { walk(it, screen, out) }
        }
    }

    fun resolveLaunchPackage(pm: PackageManager, query: String): String? {
        val target = query.trim()
        if (target.isEmpty()) return null
        val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val entries = pm.queryIntentActivities(launcher, 0).map { info ->
            val pkg = info.activityInfo.packageName
            val label = info.loadLabel(pm)?.toString().orEmpty()
            pkg to label
        }
        val low = target.lowercase(Locale.ROOT)
        entries.firstOrNull { (pkg, _) -> pkg.lowercase(Locale.ROOT) == low }?.let { return it.first }
        entries.firstOrNull { (_, label) -> label.lowercase(Locale.ROOT) == low }?.let { return it.first }
        val partial = entries.filter { (pkg, label) ->
            low in label.lowercase(Locale.ROOT) || low in pkg.lowercase(Locale.ROOT)
        }
        if (partial.isNotEmpty()) {
            return partial.minByOrNull { (_, label) -> label.length }?.first
        }
        return if ('.' in target) target else null
    }

    private fun cleanText(raw: String?): String =
        raw?.replace('\n', ' ')?.replace('\r', ' ')?.trim().orEmpty().take(MAX_LABEL_LEN)

    private fun escape(raw: String): String = raw.replace("\"", "'")
}
