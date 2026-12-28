package com.custom.widgetblur

import java.util.IdentityHashMap

/**
 * One entry per live widget layer. Operations run on the launcher UI thread.
 * A completed traversal retires removed children even if RemoteViews has already
 * disconnected them from the host. An interrupted traversal never prunes siblings.
 */
internal class LayerRegistry<V : Any, E : Any>(
    private val setEffect: (V, E?) -> Unit,
    private val restore: (V) -> Unit,
    private val restoreBackground: (V) -> Unit = {}
) {
    private class Entry<V, E>(val root: V) {
        var seen = false
        var requested = false
        var background = false
        var keepBackground = false
        var dirty = false
        var effect: E? = null
    }

    private val entries = IdentityHashMap<V, Entry<V, E>>()
    private val scopes = IdentityHashMap<V, IdentityHashMap<V, Entry<V, E>>>()

    operator fun get(view: V): V? = entries[view]?.root
    fun filtered(view: V) = entries[view]?.effect != null

    fun begin(root: V) {
        val members = scopes.getOrPut(root) { IdentityHashMap() }
        for (layer in members.values) {
            layer.seen = false
            layer.requested = false
            layer.keepBackground = false
        }
    }

    fun visit(view: V, root: V) {
        val prior = entries[view]
        if (prior != null && prior.root === root) {
            prior.seen = true
            return
        }
        if (prior != null) {
            scopes[prior.root]?.remove(view)
            release(view, prior)
        }
        val layer = Entry<V, E>(root)
        layer.seen = true
        scopes.getValue(root)[view] = layer
        entries[view] = layer
    }

    // A surviving view can change role (track -> mask, chip -> wrapper).
    // Restore only the old fill, independently of any new RenderEffect.
    fun claimBackground(view: V) {
        val layer = entries[view] ?: return
        if (!layer.seen) return
        layer.background = true
        layer.keepBackground = true
    }

    fun apply(view: V, root: V, effect: E?): Boolean {
        val layer = entries[view] ?: return false
        if (effect == null || root !== layer.root || !layer.seen) return false
        layer.requested = true
        if (layer.effect === effect && !layer.dirty) return true
        setEffect(view, effect)
        layer.effect = effect
        layer.dirty = false
        return true
    }

    fun invalidate(root: V) {
        scopes[root]?.values?.forEach { it.dirty = true }
    }

    fun finish(root: V) {
        val members = scopes[root] ?: return
        val iter = members.entries.iterator()
        while (iter.hasNext()) {
            val item = iter.next()
            val layer = item.value
            val view = item.key
            if (!layer.seen) {
                iter.remove()
                release(view, layer)
                continue
            }
            if (layer.background && !layer.keepBackground) {
                runCatching { restoreBackground(view) }
                layer.background = false
            }
            if (!layer.requested && layer.effect != null) {
                setEffect(view, null)
                layer.effect = null
            }
        }
    }

    private fun release(view: V, layer: Entry<V, E>) {
        if (entries[view] !== layer) return
        entries.remove(view)
        if (layer.effect != null) runCatching { setEffect(view, null) }
        runCatching { restore(view) }
    }

    fun clear(root: V) {
        val members = scopes.remove(root) ?: return
        for ((view, layer) in members) release(view, layer)
    }

    fun clearAll() {
        for (root in scopes.keys.toList()) clear(root)
    }
}
