package inc.`fun`.joyride.skydive

import android.content.pm.PackageManager
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.Locale
import kotlin.math.abs

/** Compact accessibility snapshot and direct AccessibilityNodeInfo click helpers. */
internal object CustomUiTree {
    data class UiNode(
        val index: Int,
        val text: String,
        val desc: String,
        val hint: String,
        val id: String,
        val resourceId: String,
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

    private const val MAX_NODES = 120
    private const val MAX_SCAN = 450
    private const val MAX_LABEL_LEN = 120

    private data class Candidate(
        val order: Int,
        val text: String,
        val desc: String,
        val hint: String,
        val shortId: String,
        val resourceId: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val focused: Boolean,
        val bounds: Rect,
        val priority: Int,
    )

    fun capture(ax: SkydiveWindows, screen: Rect): Snapshot {
        val target = resolveActiveRoot(ax) ?: return Snapshot("", "", "(screen protected or unavailable)", emptyList())
        return extractFromRoot(ax, target.first, target.second, screen)
    }

    /** Trigger Accessibility ACTION_CLICK / ACTION_LONG_CLICK on the live matching View if possible. */
    fun performNodeClick(
        ax: SkydiveWindows,
        screen: Rect,
        target: UiNode,
        longClick: Boolean = false,
    ): Boolean {
        val (root, _) = resolveActiveRoot(ax) ?: return false
        val live = findMatchingNode(root, screen, target) ?: return false
        if (longClick && !live.isLongClickable) return false
        if (!longClick && !live.isClickable) return false
        val action = if (longClick) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        return live.performAction(action)
    }

    private fun resolveActiveRoot(ax: SkydiveWindows): Pair<AccessibilityNodeInfo, String>? {
        val allWindows = ax.windows
        val focused = allWindows.firstOrNull { it.isFocused }
        val root = focused?.root
        val pkg = root?.packageName?.toString().orEmpty()
        if (focused != null && root != null && pkg != ax.packageName && navigationAllowed(focused.type, pkg, root)) {
            return root to pkg
        }
        val fallback = allWindows.firstOrNull { w ->
            val r = w.root ?: return@firstOrNull false
            val p = r.packageName?.toString().orEmpty()
            p != ax.packageName && navigationAllowed(w.type, p, r) &&
                w.type == AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: return null
        val fbRoot = fallback.root ?: return null
        return fbRoot to fbRoot.packageName?.toString().orEmpty()
    }

    private fun extractFromRoot(
        ax: SkydiveWindows,
        root: AccessibilityNodeInfo,
        pkg: String,
        screen: Rect,
    ): Snapshot {
        val scanned = mutableListOf<Candidate>()
        walk(root, screen, scanned)

        val kept = if (scanned.size <= MAX_NODES) {
            scanned
        } else {
            // Prefer interactive/editable/bottom-composer controls over long scrolled text lists.
            val topIds = scanned
                .sortedWith(compareByDescending<Candidate> { it.priority }.thenBy { it.order })
                .take(MAX_NODES)
                .map { it.order }
                .toHashSet()
            scanned.filter { it.order in topIds }
        }

        val nodes = kept.mapIndexed { idx, c ->
            UiNode(
                index = idx + 1,
                text = c.text,
                desc = c.desc,
                hint = c.hint,
                id = c.shortId,
                resourceId = c.resourceId,
                clickable = c.clickable,
                editable = c.editable,
                scrollable = c.scrollable,
                focused = c.focused,
                bounds = c.bounds,
            )
        }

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
                append(" [").append(n.bounds.left).append(',').append(n.bounds.top)
                    .append(',').append(n.bounds.right).append(',').append(n.bounds.bottom).append(']')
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

    private fun walk(node: AccessibilityNodeInfo, screen: Rect, out: MutableList<Candidate>) {
        if (out.size >= MAX_SCAN) return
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
                val isBottomBand = rect.bottom >= (screen.height() * 2) / 3
                val priority = when {
                    editable -> 5
                    clickable && (desc.isNotEmpty() || hint.isNotEmpty() || shortId.isNotEmpty()) -> 4
                    clickable -> 3
                    isBottomBand -> 2
                    desc.isNotEmpty() || hint.isNotEmpty() -> 2
                    scrollable -> 1
                    else -> 0
                }
                out.add(
                    Candidate(
                        order = out.size,
                        text = text,
                        desc = desc,
                        hint = hint,
                        shortId = shortId,
                        resourceId = fullId,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        focused = focused,
                        bounds = rect,
                        priority = priority,
                    ),
                )
            }
        }

        for (i in 0 until node.childCount) {
            if (out.size >= MAX_SCAN) break
            node.getChild(i)?.let { walk(it, screen, out) }
        }
    }

    private fun findMatchingNode(
        root: AccessibilityNodeInfo,
        screen: Rect,
        target: UiNode,
    ): AccessibilityNodeInfo? {
        val exact = mutableListOf<AccessibilityNodeInfo>()
        val loose = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_SCAN * 2) {
            val node = queue.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.intersect(screen) && rect.width() > 0 && rect.height() > 0) {
                val rid = node.viewIdResourceName.orEmpty()
                val text = if (node.isShowingHintText) "" else cleanText(node.text?.toString())
                val desc = cleanText(node.contentDescription?.toString())
                val sameIdentity = (target.resourceId.isEmpty() || rid == target.resourceId) &&
                    desc == target.desc && text == target.text && node.isClickable == target.clickable
                if (rect == target.bounds && sameIdentity) {
                    exact.add(node)
                } else if (
                    node.isClickable == target.clickable &&
                    (target.desc.isNotEmpty() && desc == target.desc ||
                        target.resourceId.isNotEmpty() && rid == target.resourceId) &&
                    abs(rect.centerX() - target.cx) <= 24 &&
                    abs(rect.centerY() - target.cy) <= 24
                ) {
                    loose.add(node)
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }
        return exact.firstOrNull() ?: loose.firstOrNull()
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
