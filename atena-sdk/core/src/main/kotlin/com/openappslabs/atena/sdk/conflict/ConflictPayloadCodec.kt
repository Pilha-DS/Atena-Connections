/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.conflict

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Optional end-to-end cipher for the conflict envelope.
 *
 * When enabled, the whole conflict document (application value, versions and
 * causal metadata) is sealed on the authorized device; the Hub/Sync only sees
 * `{ "__atena_conflict__": 2, "cipher": "...", "payload": ... }` and transports
 * it byte for byte. Resolution always happens on devices holding the key.
 */
interface ConflictPayloadCipher {
    val id: String

    /** Wraps the plaintext document element into the on-wire encrypted payload. */
    fun seal(plaintext: JsonElement): JsonElement

    /** Opens the encrypted payload; `null` means it could not be decrypted. */
    fun open(payload: JsonElement): JsonElement?

    val isEnabled: Boolean get() = id != ID_NONE

    companion object {
        const val ID_NONE = "none"
        val NONE: ConflictPayloadCipher = object : ConflictPayloadCipher {
            override val id: String = ID_NONE
            override fun seal(plaintext: JsonElement): JsonElement = plaintext
            override fun open(payload: JsonElement): JsonElement? = payload
        }
    }
}

/** AES-256-GCM cipher using only the JDK (works on Linux and Android). */
class AesGcmConflictCipher(
    key: ByteArray,
    override val id: String = "aes-gcm"
) : ConflictPayloadCipher {
    private val keyBytes: ByteArray = key.copyOf()

    init {
        require(keyBytes.size == 32 || keyBytes.size == 16) { "AES key must be 16 or 32 bytes" }
    }

    private val random = SecureRandom()

    override fun seal(plaintext: JsonElement): JsonElement {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        val encrypted = cipher.doFinal(plaintext.toString().toByteArray(Charsets.UTF_8))
        return buildJsonObject {
            put("version", 1)
            put("nonce", Base64.getEncoder().encodeToString(nonce))
            put("ciphertext", Base64.getEncoder().encodeToString(encrypted))
        }
    }

    override fun open(payload: JsonElement): JsonElement? = runCatching {
        val obj = payload.jsonObject
        val nonce = Base64.getDecoder().decode(obj["nonce"]?.jsonPrimitive?.content ?: return null)
        val encrypted = Base64.getDecoder().decode(obj["ciphertext"]?.jsonPrimitive?.content ?: return null)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        val plain = cipher.doFinal(encrypted)
        Json.parseToJsonElement(String(plain, Charsets.UTF_8))
    }.getOrNull()

    private companion object {
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
    }
}

/**
 * Serializes a [ConflictDocument] inside `AppStreamDto.data`.
 *
 * Plain format 1: `{ "__atena_conflict__": 1, "document": { ... } }`.
 * Encrypted format 2: `{ "__atena_conflict__": 2, "cipher": "<id>", "payload": { ... } }`.
 * Anything else is a legacy raw application snapshot and is migrated lazily.
 */
object ConflictEnvelopeCodec {
    const val MARKER = "__atena_conflict__"
    const val FORMAT_PLAIN = 1
    const val FORMAT_ENCRYPTED = 2

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    fun encode(document: ConflictDocument, cipher: ConflictPayloadCipher): JsonElement {
        val docElement = json.encodeToJsonElement(ConflictDocument.serializer(), document)
        return if (!cipher.isEnabled) {
            buildJsonObject {
                put(MARKER, FORMAT_PLAIN)
                put("document", docElement)
            }
        } else {
            buildJsonObject {
                put(MARKER, FORMAT_ENCRYPTED)
                put("cipher", cipher.id)
                put("payload", cipher.seal(docElement))
            }
        }
    }

    fun isEnvelope(element: JsonElement?): Boolean {
        val obj = element as? JsonObject ?: return false
        val marker = obj[MARKER] as? JsonPrimitive ?: return false
        return marker.content == FORMAT_PLAIN.toString() || marker.content == FORMAT_ENCRYPTED.toString()
    }

    fun decode(element: JsonElement?, cipher: ConflictPayloadCipher): DecodedStream? {
        if (element == null || element is JsonNull) return null
        val obj = element as? JsonObject ?: return DecodedStream.Legacy(element, deleted = false)
        val marker = (obj[MARKER] as? JsonPrimitive)?.content?.toIntOrNull()
            ?: return DecodedStream.Legacy(element, deleted = false)
        return when (marker) {
            FORMAT_PLAIN -> runCatching {
                val docEl = obj["document"] ?: return DecodedStream.Undecodable("missing document")
                val doc = json.decodeFromJsonElement(ConflictDocument.serializer(), docEl)
                DecodedStream.Document(doc, encrypted = false)
            }.getOrElse { DecodedStream.Undecodable("invalid conflict document: ${it.message}") }

            FORMAT_ENCRYPTED -> {
                val cipherId = (obj["cipher"] as? JsonPrimitive)?.content ?: ""
                if (!cipher.isEnabled || cipher.id != cipherId) {
                    DecodedStream.Undecodable("cipher mismatch: wire=$cipherId local=${cipher.id}")
                } else {
                    val payload = obj["payload"]
                    if (payload == null) {
                        DecodedStream.Undecodable("missing encrypted payload")
                    } else {
                        val plain = cipher.open(payload)
                        if (plain == null) {
                            DecodedStream.Undecodable("could not decrypt payload")
                        } else {
                            runCatching {
                                val doc = json.decodeFromJsonElement(ConflictDocument.serializer(), plain)
                                DecodedStream.Document(doc, encrypted = true)
                            }.getOrElse { DecodedStream.Undecodable("invalid decrypted document: ${it.message}") }
                        }
                    }
                }
            }

            else -> DecodedStream.Legacy(element, deleted = false)
        }
    }

    fun encodeDocumentToJson(document: ConflictDocument): JsonElement =
        json.encodeToJsonElement(ConflictDocument.serializer(), document)

    fun decodeDocumentFromJson(element: JsonElement): ConflictDocument? = runCatching {
        json.decodeFromJsonElement(ConflictDocument.serializer(), element)
    }.getOrNull()

    /** Canonical JSON: object keys sorted recursively, used for hashes and tie-breaks. */
    fun canonical(element: JsonElement?): String = when (element) {
        null, JsonNull -> "null"
        is JsonPrimitive -> element.toString()
        is JsonObject -> element.entries.sortedBy { it.key }
            .joinToString(prefix = "{", postfix = "}", separator = ",") {
                "${JsonPrimitive(it.key)}:${canonical(it.value)}"
            }
        is kotlinx.serialization.json.JsonArray -> element.joinToString(prefix = "[", postfix = "]", separator = ",") {
            canonical(it)
        }
    }
}
