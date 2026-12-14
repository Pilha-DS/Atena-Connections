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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Version/value pair passed to custom resolvers. */
data class HeadValue(
    val version: ConflictVersion,
    val value: JsonElement?
)

/** Everything a custom resolver needs to decide a conflict. */
data class ConflictContext(
    val appId: String,
    val atenaId: String,
    val contract: String,
    val base: JsonElement?,
    val heads: List<HeadValue>,
    val local: JsonElement?,
    val remote: JsonElement?,
    val conflicts: List<String>
)

sealed interface ResolverDecision {
    data class Resolved(val value: JsonElement, val note: String = "") : ResolverDecision
    data object Unresolved : ResolverDecision
    data object Manual : ResolverDecision
}

/**
 * Developer-provided resolver, registered for a specific contract and applied
 * only at ADVANCED level.
 */
interface ConflictResolver {
    val name: String
    fun resolve(context: ConflictContext): ResolverDecision
}

/** Supported CRDTs — deliberately limited to explicit types and data shapes. */
enum class CrdtType {
    /** LWW register: the causal winner's value is the register value. */
    LWW_REGISTER,

    /** G-Counter: `{ "increments": { device: n }, "decrements": { device: n } }` (PN-Counter). */
    PN_COUNTER,

    /** G-Set: JSON array of primitives; merge is the union. */
    G_SET,

    /** Observed-remove set: `{ "adds": [{ "tag": "...", "value": ... }], "removedTags": ["..."] }`. */
    OR_SET
}

/**
 * Merge implementations for the supported CRDT types. Unsupported shapes
 * return `null`, so the engine falls back to the configured conflict policy
 * instead of inventing a universal CRDT for arbitrary JSON.
 */
object CrdtMerger {

    fun merge(type: CrdtType, values: List<JsonElement?>): JsonElement? = when (type) {
        CrdtType.LWW_REGISTER -> null // resolved by the engine's total version order
        CrdtType.PN_COUNTER -> mergePnCounter(values)
        CrdtType.G_SET -> mergeGSet(values)
        CrdtType.OR_SET -> mergeOrSet(values)
    }

    private fun mergePnCounter(values: List<JsonElement?>): JsonElement? {
        val increments = sortedMapOf<String, Long>()
        val decrements = sortedMapOf<String, Long>()
        for (value in values) {
            val obj = value as? JsonObject ?: return null
            val inc = obj["increments"] as? JsonObject ?: return null
            val dec = obj["decrements"] as? JsonObject ?: return null
            for ((k, v) in inc) {
                val number = (v as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
                increments[k] = maxOf(increments[k] ?: 0L, number)
            }
            for ((k, v) in dec) {
                val number = (v as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
                decrements[k] = maxOf(decrements[k] ?: 0L, number)
            }
        }
        return buildJsonObject {
            put("increments", buildJsonObject { increments.forEach { (k, v) -> put(k, v) } })
            put("decrements", buildJsonObject { decrements.forEach { (k, v) -> put(k, v) } })
        }
    }

    private fun mergeGSet(values: List<JsonElement?>): JsonElement? {
        val elements = linkedMapOf<String, JsonPrimitive>()
        for (value in values) {
            val array = value as? JsonArray ?: return null
            for (item in array) {
                val primitive = item as? JsonPrimitive ?: return null
                elements[primitive.toString()] = primitive
            }
        }
        return JsonArray(elements.entries.sortedBy { it.key }.map { it.value })
    }

    private fun mergeOrSet(values: List<JsonElement?>): JsonElement? {
        val adds = linkedMapOf<String, JsonObject>()
        val removed = sortedSetOf<String>()
        for (value in values) {
            val obj = value as? JsonObject ?: return null
            val addList = obj["adds"] as? JsonArray ?: return null
            val removedList = obj["removedTags"] as? JsonArray ?: return null
            for (item in addList) {
                val add = item as? JsonObject ?: return null
                val tag = (add["tag"] as? JsonPrimitive)?.content ?: return null
                adds[tag] = add
            }
            for (item in removedList) {
                val tag = (item as? JsonPrimitive)?.content ?: return null
                removed += tag
            }
        }
        return buildJsonObject {
            put("adds", JsonArray(adds.entries.sortedBy { it.key }.map { it.value }))
            put("removedTags", JsonArray(removed.map { JsonPrimitive(it) }))
        }
    }

    /** Elements still visible in an OR-Set state. */
    fun orSetVisible(state: JsonElement): List<JsonElement> {
        val obj = state as? JsonObject ?: return emptyList()
        val removed = (obj["removedTags"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }?.toSet().orEmpty()
        val adds = obj["adds"] as? JsonArray ?: return emptyList()
        return adds.mapNotNull { item ->
            val add = item as? JsonObject ?: return@mapNotNull null
            val tag = (add["tag"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            if (tag in removed) null else add["value"] ?: JsonNull
        }
    }
}
