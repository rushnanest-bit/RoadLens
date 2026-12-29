package com.roadlens.app.ui

import android.app.Instrumentation
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.app.InstrumentationRegistry

@OptIn(InternalComposeUiApi::class)
object ComposeSemanticsTestHelper {

    fun waitForIdle(instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()) {
        instrumentation.waitForIdleSync()
    }

    fun waitUntilText(
        activityRule: androidx.test.ext.junit.rules.ActivityScenarioRule<*>,
        text: String,
        substring: Boolean = false,
        timeoutMs: Long = 3000L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            waitForIdle()
            var found = false
            activityRule.scenario.onActivity {
                found = hasText(text, substring)
            }
            if (found) return true
            Thread.sleep(50L)
        }
        return false
    }

    fun waitUntilContentDescription(
        activityRule: androidx.test.ext.junit.rules.ActivityScenarioRule<*>,
        description: String,
        timeoutMs: Long = 3000L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            waitForIdle()
            var found = false
            activityRule.scenario.onActivity {
                found = collectAllSemanticsNodes(useUnmergedTree = true).any { node ->
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description)
                }
            }
            if (found) return true
            Thread.sleep(50L)
        }
        return false
    }

    fun waitUntilTextGone(
        activityRule: androidx.test.ext.junit.rules.ActivityScenarioRule<*>,
        text: String,
        substring: Boolean = false,
        timeoutMs: Long = 5_000L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found = true
            activityRule.scenario.onActivity {
                found = hasText(text, substring)
            }
            if (!found) return true
            Thread.sleep(50L)
        }
        var foundAtDeadline = true
        activityRule.scenario.onActivity {
            foundAtDeadline = hasText(text, substring)
        }
        return !foundAtDeadline
    }

    fun waitUntil(
        timeoutMs: Long = 3000L,
        pollIntervalMs: Long = 50L,
        condition: () -> Boolean
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            waitForIdle()
            if (condition()) return true
            Thread.sleep(pollIntervalMs)
        }
        return condition()
    }

    fun collectAllSemanticsNodes(useUnmergedTree: Boolean = false): List<SemanticsNode> {
        val roots = mutableListOf<ViewRootForTest>()
        WindowInspector.getGlobalWindowViews().forEach { windowView ->
            collectViewRoots(windowView, roots)
        }
        val nodes = mutableListOf<SemanticsNode>()
        roots.forEach { root ->
            val rootNode = if (useUnmergedTree) {
                root.semanticsOwner.unmergedRootSemanticsNode
            } else {
                root.semanticsOwner.rootSemanticsNode
            }
            collectNodes(rootNode, nodes)
        }
        return nodes
    }

    fun findNodeWithText(
        text: String,
        substring: Boolean = false,
        useUnmergedTree: Boolean = false
    ): SemanticsNode? {
        val matcher: (SemanticsNode) -> Boolean = { node ->
            val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            val editable = node.config.getOrNull(SemanticsProperties.EditableText)?.text
            val all = if (editable != null) texts + editable else texts
            all.any { candidate ->
                if (substring) candidate.contains(text) else candidate == text
            }
        }
        return collectAllSemanticsNodes(useUnmergedTree).firstOrNull(matcher)
            ?: if (!useUnmergedTree) collectAllSemanticsNodes(useUnmergedTree = true).firstOrNull(matcher) else null
    }

    fun hasText(text: String, substring: Boolean = false): Boolean =
        findNodeWithText(text, substring) != null

    fun clickNodeWithText(text: String, substring: Boolean = false): Boolean {
        val unmergedMatches = findNodesWithText(text, substring, useUnmergedTree = true)
        val unmergedButtonAction = unmergedMatches.firstNotNullOfOrNull { node ->
            findClickableAction(node, preferNonEditable = true)
        }
        if (unmergedButtonAction != null) return unmergedButtonAction.invoke()
        val unmergedAction = unmergedMatches.firstNotNullOfOrNull { node ->
            findClickableAction(node, preferNonEditable = false)
        }
        if (unmergedAction != null) return unmergedAction.invoke()
        val merged = findNodeWithText(text, substring, useUnmergedTree = false)
        val mergedAction = merged?.let { findClickableAction(it, preferNonEditable = false) } ?: return false
        return mergedAction.invoke()
    }

    fun setTextAtIndex(index: Int, value: String): Boolean {
        val editableNodes = collectAllSemanticsNodes().filter {
            it.config.getOrNull(SemanticsActions.SetText) != null
        }
        val target = editableNodes.getOrNull(index) ?: return false
        val action = target.config.getOrNull(SemanticsActions.SetText)?.action ?: return false
        return action.invoke(androidx.compose.ui.text.AnnotatedString(value))
    }

    fun performImeActionAtIndex(index: Int): Boolean {
        val imeNodes = collectAllSemanticsNodes().filter {
            it.config.getOrNull(SemanticsActions.OnImeAction) != null
        }
        val target = imeNodes.getOrNull(index) ?: return false
        val action = target.config.getOrNull(SemanticsActions.OnImeAction)?.action ?: return false
        return action.invoke()
    }

    private fun findNodesWithText(
        text: String,
        substring: Boolean,
        useUnmergedTree: Boolean
    ): List<SemanticsNode> {
        val matcher: (SemanticsNode) -> Boolean = { node ->
            val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            val editable = node.config.getOrNull(SemanticsProperties.EditableText)?.text
            val all = if (editable != null) texts + editable else texts
            all.any { candidate ->
                if (substring) candidate.contains(text) else candidate == text
            }
        }
        return collectAllSemanticsNodes(useUnmergedTree).filter(matcher)
    }

    private fun findClickableAction(node: SemanticsNode, preferNonEditable: Boolean): (() -> Boolean)? {
        var current: SemanticsNode? = node
        while (current != null) {
            val isEditable = current.config.getOrNull(SemanticsActions.SetText) != null
            val onClick = current.config.getOrNull(SemanticsActions.OnClick)?.action
            if (onClick != null && (!preferNonEditable || !isEditable)) return onClick
            current = current.parent
        }
        return null
    }

    private fun collectViewRoots(view: View, out: MutableList<ViewRootForTest>) {
        if (view is ViewRootForTest) {
            out.add(view)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectViewRoots(view.getChildAt(i), out)
            }
        }
    }

    private fun collectNodes(node: SemanticsNode, out: MutableList<SemanticsNode>) {
        out.add(node)
        node.children.forEach { child ->
            collectNodes(child, out)
        }
    }
}
