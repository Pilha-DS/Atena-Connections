/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.conflict

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** Result of merging independent fields of JSON values. */
data class JsonMergeResult(
    /** Present only when [conflicts] is empty. */
    val value: JsonElement?,
    val conflicts: List<String>,
    val mergedFields: List<String>
)

/**
 * Field-level and three-way JSON merge.
 *
 * Only JSON objects are merged field by field; arrays and scalars are atomic.
 * Missing object keys are a valid value (deletion of the field), distinct from
 * an explicit JSON `null`.
 */
object JsonMerge {

    private data class Slot(val present: Boolean, val value: JsonElement?) {
        companion object {
            val MISSING = Slot(false, null)
            fun of(element: JsonElement?): Slot = Slot(true, element ?: JsonNull)
        }
    }

    fun threeWay(base: JsonElement?, heads: List<JsonElement?>): JsonMergeResult {
        val conflicts = linkedSetOf<String>()
        val mergedFields = linkedSetOf<String>()
        val merged = mergeNode(
            path = "$",
            base = base?.let(Slot::of),
            heads = heads.map { Slot.of(it) },
            conflicts = conflicts,
            mergedFields = mergedFields
        )
        return JsonMergeResult(
            value = if (conflicts.isEmpty()) merged.elementOrNull() else null,
            conflicts = conflicts.toList(),
            mergedFields = mergedFields.toList()
        )
    }

    /** Two-way field merge when no common ancestor is available. */
    fun twoWay(heads: List<JsonElement?>): JsonMergeResult {
        val conflicts = linkedSetOf<String>()
        val mergedFields = linkedSetOf<String>()
        val merged = mergeNode(
            path = "$",
            base = null,
            heads = heads.map { Slot.of(it) },
            conflicts = conflicts,
            mergedFields = mergedFields
        )
        return JsonMergeResult(
            value = if (conflicts.isEmpty()) merged.elementOrNull() else null,
            conflicts = conflicts.toList(),
            mergedFields = mergedFields.toList()
        )
    }

    private sealed interface MergedSlot {
        fun elementOrNull(): JsonElement?
        data class Present(val value: JsonElement) : MergedSlot {
            override fun elementOrNull(): JsonElement = value
        }
        data object Absent : MergedSlot {
            override fun elementOrNull(): JsonElement? = null
        }
        data class Chosen(val slot: Slot) : MergedSlot {
            override fun elementOrNull(): JsonElement? = slot.value
        }
    }

    private fun mergeNode(
        path: String,
        base: Slot?,
        heads: List<Slot>,
        conflicts: MutableSet<String>,
        mergedFields: MutableSet<String>
    ): MergedSlot {
        // All present and equal -> no conflict.
        val distinctHeads = heads.map { it.key() }.toSet()
        if (distinctHeads.size <= 1) {
            val only = heads.first()
            if (base != null && only.key() == base.key()) return MergedSlot.Chosen(only)
            if (base == null && only.present) mergedFields += path
            return MergedSlot.Chosen(only)
        }
        val baseSlot = base ?: Slot.MISSING
        val changed = heads.filter { it.key() != baseSlot.key() }
        val distinctChanged = changed.map { it.key() }.toSet()
        if (distinctChanged.size == 1) {
            val chosen = changed.first()
            if (chosen.present) mergedFields += path
            return MergedSlot.Chosen(chosen)
        }

        // Multiple different changes. Objects can be merged recursively.
        val allObject = heads.all { it.present && it.value is JsonObject }
        if (allObject) {
            val baseObject = (base?.takeIf { it.present }?.value) as? JsonObject
            val headObjects = heads.map { it.value as JsonObject }
            val keys = linkedSetOf<String>()
            baseObject?.keys?.let { keys.addAll(it) }
            headObjects.forEach { keys.addAll(it.keys) }
            val result = linkedMapOf<String, JsonElement>()
            val conflictsBefore = conflicts.size
            for (key in keys) {
                val childPath = if (path == "$") key else "$path.$key"
                val baseChild = baseObject?.get(key)?.let(Slot::of) ?: Slot.MISSING
                val headChildren = headObjects.map { obj ->
                    if (obj.containsKey(key)) Slot.of(obj[key]) else Slot.MISSING
                }
                val merged = mergeNode(childPath, baseChild, headChildren, conflicts, mergedFields)
                when (merged) {
                    is MergedSlot.Present -> result[key] = merged.value
                    is MergedSlot.Chosen -> if (merged.slot.present) result[key] = merged.slot.value ?: JsonNull
                    MergedSlot.Absent -> Unit
                }
            }
            if (conflicts.size == conflictsBefore) {
                return MergedSlot.Present(buildJsonObject { result.forEach { (k, v) -> put(k, v) } })
            }
            // A child already recorded the precise conflicting path.
            return MergedSlot.Chosen(changed.first())
        }

        conflicts += path
        // Deterministic placeholder: the changed head with the smallest canonical value.
        val placeholder = changed.minByOrNull { ConflictEnvelopeCodec.canonical(it.value) } ?: heads.first()
        return MergedSlot.Chosen(placeholder)
    }

    private fun Slot.key(): String =
        if (!present) "<missing>" else "v:${ConflictEnvelopeCodec.canonical(value)}"
}
