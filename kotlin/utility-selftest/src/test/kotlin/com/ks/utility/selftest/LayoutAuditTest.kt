package com.ks.utility.selftest

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LayoutAuditTest {
    private val window = Box("window", 0f, 0f, 1000f, 2000f)
    private fun box(id: String, l: Float, t: Float, r: Float, b: Float, vararg kids: Box, scrollable: Boolean = false, layered: Boolean = false) =
        Box(id, l, t, r, b, kids.toList(), scrollable, layered)
    private fun audit(root: Box, tolerance: Float = 1f) = LayoutAudit.audit(window, root, tolerance).map { it.problem to it.id }

    @Test fun aCleanLayoutHasNoIssue() {
        val root = box("root", 0f, 0f, 1000f, 2000f, box("title", 10f, 10f, 990f, 100f), box("list", 10f, 110f, 990f, 1990f))
        assertEquals(emptyList(), audit(root))
    }

    @Test fun clippedByTheWindowAndByItsParent() {
        val root = box("root", 0f, 0f, 1000f, 2000f, box("card", 10f, 10f, 500f, 500f, box("wide", 20f, 20f, 700f, 80f)), box("low", 10f, 1900f, 400f, 2100f))
        assertEquals(listOf(LayoutProblem.OUTSIDE_PARENT to "wide", LayoutProblem.OUTSIDE_WINDOW to "low"), audit(root))
    }

    @Test fun theToleranceDecidesTheEdge() {
        val root = box("root", 0f, 0f, 1000f, 2000f, box("a", 0f, 0f, 1001f, 50f))
        assertEquals(emptyList(), audit(root, 1f))
        assertEquals(listOf(LayoutProblem.OUTSIDE_WINDOW to "a"), audit(root, 0.5f))
    }

    @Test fun zeroAndSqueezedSize() {
        val root = box("root", 0f, 0f, 1000f, 2000f, box("zero", 10f, 10f, 10f, 80f), box("thin", 20f, 100f, 22f, 180f), box("ok", 30f, 200f, 300f, 260f))
        assertEquals(listOf(LayoutProblem.EMPTY to "zero", LayoutProblem.SQUEEZED to "thin"), audit(root))
    }

    @Test fun overlappingSiblingsButNotTouchingOnesOrLayers() {
        val a = box("a", 0f, 0f, 100f, 100f); val b = box("b", 50f, 50f, 200f, 200f); val c = box("c", 100f, 0f, 300f, 40f)
        assertEquals(listOf(LayoutProblem.OVERLAP to "a"), audit(box("root", 0f, 0f, 1000f, 2000f, a, b, c)))
        assertEquals(emptyList(), audit(box("root", 0f, 0f, 1000f, 2000f, a, b, c, layered = true)))
    }

    @Test fun aScrollingListAndItsDescendantsMayLeaveParentAndWindow() {
        val row2 = box("row2", 0f, 1950f, 1000f, 2200f, box("cell", 10f, 1960f, 990f, 2190f))
        val list = box("list", 0f, 0f, 1000f, 500f, box("row", 0f, 450f, 1000f, 700f), row2, scrollable = true)
        assertEquals(emptyList(), audit(box("root", 0f, 0f, 1000f, 2000f, list)))
        // Non-scrollable child overflow inside a scrollable list is still caught, as is the list itself outside the window.
        val badRow = box("badRow", 0f, 1950f, 1000f, 2200f, box("overflow", 10f, 1960f, 1100f, 2190f))
        val badList = box("badList", 0f, 0f, 1000f, 2100f, badRow, scrollable = true)
        assertEquals(
            listOf(LayoutProblem.OUTSIDE_WINDOW to "badList", LayoutProblem.OUTSIDE_PARENT to "overflow"),
            audit(box("root", 0f, 0f, 1000f, 2000f, badList)),
        )
    }

    @Test fun englishWhileHindiIsOn() {
        val texts = listOf("सेटिंग्स", "Settings", "KS Vault", "KS Vault में लॉगिन", "Export PDF", "12:30", "PDF", "Books", "")
        assertEquals(listOf("Settings", "Export PDF", "Books"), LayoutAudit.englishInHindi(texts, listOf("KS Vault", "pdf")))
        assertEquals(listOf("Settings", "Books"), LayoutAudit.englishInHindi(texts, listOf("KS Vault", "pdf", "Export")))
        assertEquals(listOf("Settings", "KS Vault", "Export PDF", "PDF", "Books"), LayoutAudit.englishInHindi(texts))
        assertTrue(LayoutAudit.englishInHindi(listOf("Books"), listOf("ks")).isNotEmpty(), "an allowed word is whole words only")
    }
}
