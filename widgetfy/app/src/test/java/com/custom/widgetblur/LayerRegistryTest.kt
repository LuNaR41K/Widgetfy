package com.custom.widgetblur

import org.junit.Assert.*
import org.junit.Test

class LayerRegistryTest {
    // Equal values with different identities model recycled or duplicate views.
    private data class Node(val id: Int)
    private val a = Node(0)
    private val b = Node(0)
    private val child = Node(1)
    private val effect = Any()
    private val writes = mutableListOf<Any?>()
    private val restored = mutableListOf<Node>()
    private val clearedFills = mutableListOf<Node>()
    private val registry = LayerRegistry<Node, Any>(
        { _, e -> writes.add(e) }, { restored.add(it) }, { clearedFills.add(it) }
    )

    private fun render(root: Node, view: Node = child, color: Any = effect) {
        registry.begin(root)
        registry.visit(view, root)
        assertTrue(registry.apply(view, root, color))
        registry.finish(root)
    }

    @Test fun repeatedPassSkipsWritesUntilChangedOrInvalidated() {
        render(a)
        render(a)
        registry.invalidate(b)
        render(a)
        assertEquals(listOf(effect), writes)
        registry.invalidate(a)
        render(a)
        val other = Any()
        render(a, color = other)
        assertEquals(listOf(effect, effect, other), writes)
    }

    @Test fun removingTintLeavesViewInScopeAndClearsOnlyOnce() {
        render(a)
        repeat(2) {
            registry.begin(a)
            registry.visit(child, a)
            assertFalse(registry.apply(child, a, null))
            registry.finish(a)
        }
        assertSame(a, registry[child])
        assertFalse(registry.filtered(child))
        assertEquals(listOf(effect, null), writes)
        assertTrue(restored.isEmpty())
    }

    @Test fun interruptedTraversalDoesNotPruneSiblings() {
        render(a)
        registry.begin(a)
        assertTrue(registry.filtered(child))
        assertFalse(registry.apply(child, a, Any()))
        render(a)
        assertTrue(restored.isEmpty())
        registry.begin(a)
        registry.finish(a)
        registry.clear(a)
        assertNull(registry[child])
        assertEquals(listOf(child), restored)
        assertEquals(listOf(effect, null), writes)
    }

    @Test fun oldRootCannotOverrideReparentedChild() {
        render(a)
        render(b)
        assertFalse(registry.apply(child, a, Any()))
        registry.clear(a)
        assertSame(b, registry[child])
        assertEquals(listOf(effect, null, effect), writes)
        assertEquals(listOf(child), restored)
    }

    @Test fun survivingTrackCanBecomeAMaskAndBackWithoutOverlappingPaint() {
        fun track() {
            registry.begin(a)
            registry.visit(child, a)
            registry.claimBackground(child)
            registry.finish(a)
        }
        repeat(3) { track() }
        assertTrue(clearedFills.isEmpty())
        repeat(3) { render(a) }
        assertSame(child, clearedFills.single())
        assertTrue(registry.filtered(child))
        track()
        assertEquals(listOf(effect, null), writes)
        assertTrue(restored.isEmpty())
    }

    @Test fun unfinishedResizeKeepsCurrentPlateAndDoesNotTouchOtherHosts() {
        val twin = Node(1)
        for ((root, view) in listOf(a to child, b to twin)) {
            registry.begin(root)
            registry.visit(view, root)
            registry.claimBackground(view)
            registry.finish(root)
        }
        registry.begin(a)
        registry.visit(child, a)
        assertTrue(clearedFills.isEmpty())
        render(a)
        assertSame(child, clearedFills.single())
        assertSame(b, registry[twin])
        registry.clear(b)
        assertSame(twin, restored.single())
    }

    @Test fun independentRootsReleaseOnlyOwnedEffects() {
        val twin = Node(1)
        render(a)
        registry.begin(b)
        registry.visit(twin, b)
        registry.finish(b)
        registry.clear(b)
        assertSame(twin, restored.single())
        assertSame(a, registry[child])
        assertNull(registry[twin])
        assertEquals(listOf(effect), writes)
        registry.clearAll()
        registry.clearAll()
        assertEquals(listOf(effect, null), writes)
        assertEquals(2, restored.size)
    }
}
