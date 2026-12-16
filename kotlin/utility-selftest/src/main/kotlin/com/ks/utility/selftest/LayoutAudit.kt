package com.ks.utility.selftest

/** A rectangle in pixels, with the boxes inside it: from Compose bounds, `onGloballyPositioned` or a `uiautomator dump`. */
class Box(
    val id: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val children: List<Box> = emptyList(),
    /** Its descendants may lie outside it and the window (a scrolling list), so they are not checked against either. */
    val scrollable: Boolean = false,
    /** Its children may overlap each other (stacked layers). */
    val layered: Boolean = false,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

enum class LayoutProblem { OUTSIDE_WINDOW, OUTSIDE_PARENT, EMPTY, SQUEEZED, OVERLAP }

class LayoutIssue(val problem: LayoutProblem, val id: String, val detail: String) {
    override fun toString(): String = "$problem $id: $detail"
}

/** Layout checks on plain geometry (D61 section 3): no Compose, no Android. */
object LayoutAudit {
    /**
     * Problems under [root], the topmost box, inside [window]: a box outside the window or its parent by more than
     * [tolerance], a box of no size, one narrower or lower than [minSize], two siblings overlapping by more than
     * [tolerance] in both directions.
     */
    fun audit(window: Box, root: Box, tolerance: Float = 1f, minSize: Float = 4f): List<LayoutIssue> {
        val issues = mutableListOf<LayoutIssue>()
        fun outside(b: Box, o: Box) = maxOf(o.left - b.left, o.top - b.top, b.right - o.right, b.bottom - o.bottom)
        fun visit(b: Box, parent: Box?, inScrollable: Boolean) {
            if (b.width <= 0f || b.height <= 0f) issues += LayoutIssue(LayoutProblem.EMPTY, b.id, "size ${b.width} x ${b.height}")
            else if (minOf(b.width, b.height) < minSize) issues += LayoutIssue(LayoutProblem.SQUEEZED, b.id, "size ${b.width} x ${b.height}")
            if (!inScrollable && outside(b, window) > tolerance) issues += LayoutIssue(LayoutProblem.OUTSIDE_WINDOW, b.id, "${outside(b, window)} px outside the window")
            else if (parent != null && !parent.scrollable && outside(b, parent) > tolerance) issues += LayoutIssue(LayoutProblem.OUTSIDE_PARENT, b.id, "${outside(b, parent)} px outside ${parent.id}")
            if (!b.layered) for (i in b.children.indices) for (j in i + 1 until b.children.size) {
                val (p, q) = b.children[i] to b.children[j]
                val across = minOf(p.right, q.right) - maxOf(p.left, q.left)
                val down = minOf(p.bottom, q.bottom) - maxOf(p.top, q.top)
                if (across > tolerance && down > tolerance) issues += LayoutIssue(LayoutProblem.OVERLAP, p.id, "overlaps ${q.id} by $across x $down")
            }
            val childInScrollable = inScrollable || b.scrollable
            b.children.forEach { visit(it, b, childInScrollable) }
        }
        visit(root, null, false)
        return issues
    }

    /**
     * The texts that are English while Hindi is on: a Latin letter in them and no Devanagari. [allowed] (brand names,
     * file types, such as `KS Vault` or `PDF`) is taken out first, as whole words, ignoring case.
     */
    fun englishInHindi(texts: Collection<String>, allowed: Collection<String> = emptyList()): List<String> {
        val words = allowed.filter { it.isNotBlank() }.map { Regex("(?<![\\p{L}\\p{N}])${Regex.escape(it.trim())}(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE) }
        fun has(text: String, script: Character.UnicodeScript) = text.any { it.isLetter() && Character.UnicodeScript.of(it.code) == script }
        return texts.filter { text ->
            !has(text, Character.UnicodeScript.DEVANAGARI) && has(words.fold(text) { t, w -> w.replace(t, " ") }, Character.UnicodeScript.LATIN)
        }
    }
}
