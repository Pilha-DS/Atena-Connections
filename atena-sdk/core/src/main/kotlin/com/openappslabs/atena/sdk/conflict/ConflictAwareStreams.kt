/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.conflict

import com.openappslabs.atena.sdk.Identifiers
import com.openappslabs.atena.sdk.model.AppBlobDto
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.PushOutcome
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory

/**
 * Conflict-aware decorator over the existing [AppStreams] replica.
 *
 * It preserves the transport contract: the wrapped conflict document is stored
 * in `data` (opaque to Hub and Sync), while the active application value is
 * exposed through [resolvedStream]. All policy decisions happen per
 * `(app_id, contract)` inside this device.
 */
class ConflictAwareStreams(
    private val base: AppStreams,
    private val deviceId: String,
    private val policies: () -> ConflictPolicyRegistry,
    private val conflictStore: ConflictStore,
    private val cipher: ConflictPayloadCipher = ConflictPayloadCipher.NONE,
    private val resolvers: () -> Map<String, ConflictResolver> = { emptyMap() },
    private val crdtContracts: () -> Map<String, CrdtType> = { emptyMap() },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onResult: ((ConflictResolutionResult) -> Unit)? = null
) : AppStreams {

    private val log = LoggerFactory.getLogger(ConflictAwareStreams::class.java)
    private val lock = Any()
    private val lastResults = ConcurrentHashMap<String, ConflictResolutionResult>()

    // --- AppStreams delegation -------------------------------------------

    override fun list(limit: Int): List<AppStreamSummaryDto> = base.list(limit)

    override fun read(appId: String, atenaId: String): AppStreamDto? = base.read(appId, atenaId)

    override fun etag(appId: String, atenaId: String): String? = base.etag(appId, atenaId)

    override fun exists(appId: String, atenaId: String): Boolean = base.exists(appId, atenaId)

    override fun push(appId: String, atenaId: String, request: AppStreamPushRequest): PushOutcome =
        executePush(appId, atenaId, request).also { execution ->
            execution.result?.let { notifyResult(appId, atenaId, it) }
        }.outcome

    /** Structured local publish returning the conflict/persistence result. */
    fun pushResolved(appId: String, atenaId: String, request: AppStreamPushRequest): ConflictResolutionResult {
        val execution = executePush(appId, atenaId, request)
        val result = execution.result ?: outcomeToResult(execution.outcome, appId, atenaId)
        notifyResult(appId, atenaId, result)
        return result
    }

    override fun delete(appId: String, atenaId: String, version: Long?): AppStreamDto? {
        val (stream, result) = executeDelete(appId, atenaId, version)
        result?.let { notifyResult(appId, atenaId, it) }
        return stream
    }

    override fun applyRemote(remote: AppStreamDto): Boolean {
        val (changed, result) = executeApplyRemote(remote)
        result?.let { notifyResult(remote.appId, remote.atenaId, it) }
        return changed
    }

    override fun listBlobs(appId: String, atenaId: String, includeDeleted: Boolean): List<AppBlobDto> =
        base.listBlobs(appId, atenaId, includeDeleted)

    override fun findBlob(appId: String, atenaId: String, name: String): AppBlobDto? =
        base.findBlob(appId, atenaId, name)

    override fun putBlob(
        appId: String,
        atenaId: String,
        name: String,
        hash: String,
        size: Long,
        contentType: String
    ): String? = base.putBlob(appId, atenaId, name, hash, size, contentType)

    override fun deleteBlob(appId: String, atenaId: String, name: String): String? =
        base.deleteBlob(appId, atenaId, name)

    override fun referencedBlobHashes(): Set<String> = base.referencedBlobHashes()

    override fun blobReferenced(hash: String): Boolean = base.blobReferenced(hash)

    // --- Conflict-aware public API ---------------------------------------

    /** Active application view (unwrapped) of a stream, including logical tombstones. */
    fun resolvedStream(appId: String, atenaId: String): AppStreamDto? = synchronized(lock) {
        val dto = base.read(appId, atenaId) ?: return@synchronized null
        val record = loadRecord(appId, atenaId)
        val doc = loadLocalDocument(appId, atenaId, dto, record)
        if (doc == null) dto else resolvedView(dto, doc)
    }

    fun lastResult(appId: String, atenaId: String): ConflictResolutionResult? =
        lastResults[key(appId, atenaId)]

    fun conflictState(appId: String, atenaId: String): ConflictState? = synchronized(lock) {
        val dto = base.read(appId, atenaId)
        val record = loadRecord(appId, atenaId)
        val doc = loadLocalDocument(appId, atenaId, dto, record) ?: return@synchronized null
        val contract = dto?.contract?.ifEmpty { null } ?: record?.contract ?: ""
        val policy = policies().policyFor(appId, contract)
        val info = doc.history.map { it.toInfo() }
        val preserved = doc.history.filter { it.isPreserved() }.map { it.toInfo() }
        ConflictState(
            appId = appId,
            atenaId = atenaId,
            contract = contract,
            policy = policy.copy(
                level = if (policy.policyVersion >= doc.policyVersion) policy.level
                else ConflictPolicyRegistry.maxLevel(policy.level, ConflictLevel.parse(doc.policyLevel)),
                policyVersion = maxOf(policy.policyVersion, doc.policyVersion)
            ),
            active = doc.active.toInfo(),
            preserved = preserved,
            history = info,
            pendingManual = doc.pendingManual,
            conflictId = doc.conflictId.ifEmpty { null },
            unresolvedFields = doc.unresolvedFields,
            resolvedBy = doc.resolvedBy
        )
    }

    fun pendingConflicts(): List<ConflictSummary> = synchronized(lock) {
        val summaries = runCatching { base.list(limit = Int.MAX_VALUE) }.getOrDefault(emptyList())
        val keys = linkedSetOf<Pair<String, String>>()
        summaries.forEach { keys += it.appId to it.atenaId }
        runCatching { conflictStore.list() }.getOrDefault(emptyList()).forEach { keys += it.appId to it.atenaId }
        keys.mapNotNull { (appId, atenaId) ->
            val state = conflictState(appId, atenaId) ?: return@mapNotNull null
            if (!state.pendingManual && state.preserved.isEmpty()) return@mapNotNull null
            ConflictSummary(
                appId = appId,
                atenaId = atenaId,
                contract = state.contract,
                conflictId = state.conflictId ?: "",
                fields = state.unresolvedFields,
                activeVersionId = state.active.versionId,
                preservedCount = state.preserved.size,
                policyLevel = state.policy.level,
                pendingManual = state.pendingManual
            )
        }
    }

    fun resolveManually(
        appId: String,
        atenaId: String,
        value: kotlinx.serialization.json.JsonElement,
        expectedConflictId: String? = null
    ): ConflictResolutionResult {
        val result = synchronized(lock) {
            val dto = base.read(appId, atenaId)
                ?: return@synchronized ConflictResolutionResult.Failed("stream not found")
            val record = loadRecord(appId, atenaId)
            val doc = loadLocalDocument(appId, atenaId, dto, record)
                ?: return@synchronized ConflictResolutionResult.Failed(
                    "could not decode local stream", stream = dto
                )
            if (!doc.pendingManual) {
                return@synchronized ConflictResolutionResult.Failed(
                    "no pending manual conflict", stream = resolvedView(dto, doc)
                )
            }
            if (expectedConflictId != null && doc.conflictId != expectedConflictId) {
                return@synchronized ConflictResolutionResult.Failed(
                    "conflict id mismatch: expected $expectedConflictId, current ${doc.conflictId}",
                    stream = resolvedView(dto, doc)
                )
            }
            val contract = dto.contract.ifEmpty { record?.contract.orEmpty() }
            val policy = effectiveLocalPolicy(appId, contract, doc)
            val newDoc = ConflictEngine.resolveManualDocument(
                current = doc,
                value = value,
                deleted = false,
                policy = policy,
                deviceId = deviceId,
                now = clock()
            )
            val previous = record
            val newRecord = ConflictRecord(
                appId = appId,
                atenaId = atenaId,
                contract = contract,
                document = newDoc,
                appliedOperationIds = boundedOps(record?.appliedOperationIds.orEmpty(), newDoc.active.operationId),
                policyVersion = maxOf(policy.policyVersion, doc.policyVersion),
                updatedAt = clock()
            )
            val saved = persistRecord(appId, atenaId, newRecord, previous)
            if (!saved) {
                return@synchronized ConflictResolutionResult.Failed(
                    "could not persist manual resolution", persistence = true, stream = resolvedView(dto, doc)
                )
            }
            val raw = rawDtoFor(dto, newDoc, contract)
            val outcome = base.push(
                appId,
                atenaId,
                AppStreamPushRequest(
                    contract = contract,
                    updatedAt = newDoc.active.updatedAt,
                    originDeviceId = newDoc.active.originDeviceId,
                    data = ConflictEnvelopeCodec.encode(newDoc, cipher),
                    operationId = newDoc.active.operationId
                )
            )
            if (outcome !is PushOutcome.Applied) {
                restoreRecord(appId, atenaId, previous)
                return@synchronized ConflictResolutionResult.Failed(
                    "could not persist manual resolution stream", persistence = true, stream = resolvedView(dto, doc)
                )
            }
            val resolved = resolvedView(raw, newDoc)
            ConflictResolutionResult.AutoResolved(
                stream = resolved,
                method = ResolutionMethod.MANUAL
            )
        }
        notifyResult(appId, atenaId, result)
        return result
    }

    fun recoverVersion(appId: String, atenaId: String, versionId: String): ConflictResolutionResult {
        val result = synchronized(lock) {
            val dto = base.read(appId, atenaId)
                ?: return@synchronized ConflictResolutionResult.Failed("stream not found")
            val record = loadRecord(appId, atenaId)
            val doc = loadLocalDocument(appId, atenaId, dto, record)
                ?: return@synchronized ConflictResolutionResult.Failed("could not decode local stream", stream = dto)
            val candidate = (listOf(doc.active) + doc.history).firstOrNull { it.versionId == versionId }
                ?: return@synchronized ConflictResolutionResult.Failed(
                    "version not found: $versionId", stream = resolvedView(dto, doc)
                )
            if (candidate.versionId == doc.active.versionId) {
                return@synchronized ConflictResolutionResult.Applied(resolvedView(dto, doc))
            }
            val contract = dto.contract.ifEmpty { record?.contract.orEmpty() }
            val policy = effectiveLocalPolicy(appId, contract, doc)
            val newDoc = ConflictEngine.createLocalDocument(
                current = doc,
                value = candidate.value,
                deleted = candidate.deleted,
                requestedUpdatedAt = clock(),
                originDeviceId = deviceId,
                policy = policy,
                operationId = "recover-${candidate.versionId}"
            )
            val previous = record
            val newRecord = ConflictRecord(
                appId = appId,
                atenaId = atenaId,
                contract = contract,
                document = newDoc,
                appliedOperationIds = boundedOps(record?.appliedOperationIds.orEmpty(), newDoc.active.operationId),
                policyVersion = maxOf(policy.policyVersion, doc.policyVersion),
                updatedAt = clock()
            )
            if (!persistRecord(appId, atenaId, newRecord, previous)) {
                return@synchronized ConflictResolutionResult.Failed(
                    "could not persist version recovery", persistence = true, stream = resolvedView(dto, doc)
                )
            }
            val outcome = base.push(
                appId,
                atenaId,
                AppStreamPushRequest(
                    contract = contract,
                    updatedAt = newDoc.active.updatedAt,
                    originDeviceId = newDoc.active.originDeviceId,
                    data = ConflictEnvelopeCodec.encode(newDoc, cipher),
                    operationId = newDoc.active.operationId
                )
            )
            if (outcome !is PushOutcome.Applied) {
                restoreRecord(appId, atenaId, previous)
                return@synchronized ConflictResolutionResult.Failed(
                    "could not persist recovered version", persistence = true, stream = resolvedView(dto, doc)
                )
            }
            ConflictResolutionResult.AutoResolved(
                stream = resolvedView(rawDtoFor(dto, newDoc, contract), newDoc),
                method = ResolutionMethod.MANUAL,
                preservedVersions = newDoc.history.filter { it.isPreserved() }.map { it.toInfo() }
            )
        }
        notifyResult(appId, atenaId, result)
        return result
    }

    // --- Local push -------------------------------------------------------

    private data class PushExecution(val outcome: PushOutcome, val result: ConflictResolutionResult?)

    private fun executePush(appId: String, atenaId: String, request: AppStreamPushRequest): PushExecution {
        if (!Identifiers.contract(request.contract)) {
            return PushExecution(PushOutcome.Invalid, ConflictResolutionResult.Failed("invalid contract"))
        }
        if (request.data == null) {
            return PushExecution(PushOutcome.Invalid, ConflictResolutionResult.Failed("data is required"))
        }
        return synchronized(lock) {
            val currentDto = base.read(appId, atenaId)
            val record = loadRecord(appId, atenaId)
            val currentDoc = if (currentDto == null) {
                record?.document
            } else {
                val decoded = decodeStream(currentDto.data, currentDto.deleted)
                when (decoded) {
                    is DecodedStream.Undecodable -> return@synchronized PushExecution(
                        PushOutcome.Invalid,
                        ConflictResolutionResult.Failed(
                            "cannot decode local stream: ${decoded.reason}", stream = currentDto
                        )
                    )
                    else -> {
                        val baseDoc = ConflictEngine.documentFor(decoded, currentDto)!!
                        combineLocalDocuments(appId, request.contract, baseDoc, record?.document)
                    }
                }
            }
            if (!request.force && currentDto != null && currentDto.contract.isNotEmpty() &&
                currentDto.contract != request.contract
            ) {
                val resolved = currentDoc?.let { resolvedView(currentDto, it) } ?: currentDto
                return@synchronized PushExecution(
                    PushOutcome.Conflict(
                        "contract mismatch: stored ${currentDto.contract}, sent ${request.contract}",
                        currentDto
                    ),
                    ConflictResolutionResult.Failed(
                        "contract mismatch: stored ${currentDto.contract}, sent ${request.contract}",
                        stream = resolved
                    )
                )
            }
            if (!request.force && request.baseRevision != null && currentDto != null &&
                currentDto.revision != request.baseRevision
            ) {
                return@synchronized PushExecution(
                    PushOutcome.Conflict(
                        "revision mismatch: stored ${currentDto.revision}, based on ${request.baseRevision}",
                        currentDto
                    ),
                    ConflictResolutionResult.Failed(
                        "revision mismatch: stored ${currentDto.revision}, based on ${request.baseRevision}",
                        stream = currentDoc?.let { resolvedView(currentDto, it) }
                    )
                )
            }
            val policy = effectiveLocalPolicy(appId, request.contract, currentDoc)
            val origin = request.originDeviceId.trim().take(128).ifEmpty { deviceId }
            val newDoc = ConflictEngine.createLocalDocument(
                current = currentDoc,
                value = request.data,
                deleted = false,
                requestedUpdatedAt = request.updatedAt,
                originDeviceId = origin,
                policy = policy,
                operationId = request.operationId
            )
            val operationId = newDoc.active.operationId
            if (operationId.isNotEmpty() && record?.appliedOperationIds?.contains(operationId) == true) {
                // Idempotent retry: no duplicate version/history/clock tick.
                val existing = if (currentDto != null && currentDoc != null) {
                    resolvedView(currentDto, currentDoc)
                } else {
                    resolvedView(baseDtoFor(appId, atenaId, request.contract, currentDoc ?: newDoc), currentDoc ?: newDoc)
                }
                return@synchronized PushExecution(
                    PushOutcome.Applied(currentDto ?: baseDtoFor(appId, atenaId, request.contract, currentDoc ?: newDoc)),
                    ConflictResolutionResult.Applied(existing)
                )
            }

            val previous = record
            val newRecord = ConflictRecord(
                appId = appId,
                atenaId = atenaId,
                contract = request.contract,
                document = newDoc,
                appliedOperationIds = boundedOps(record?.appliedOperationIds.orEmpty(), operationId),
                policyVersion = maxOf(policy.policyVersion, currentDoc?.policyVersion ?: 1),
                updatedAt = clock()
            )
            if (!persistRecord(appId, atenaId, newRecord, previous)) {
                val stream = currentDto?.let { dto ->
                    currentDoc?.let { resolvedView(dto, it) } ?: dto
                }
                return@synchronized PushExecution(
                    PushOutcome.Invalid,
                    ConflictResolutionResult.Failed(
                        "could not persist conflict metadata", persistence = true, stream = stream
                    )
                )
            }
            val encoded = ConflictEnvelopeCodec.encode(newDoc, cipher)
            val outcome = base.push(
                appId,
                atenaId,
                AppStreamPushRequest(
                    contract = request.contract,
                    updatedAt = newDoc.active.updatedAt,
                    baseRevision = request.baseRevision,
                    originDeviceId = newDoc.active.originDeviceId,
                    force = request.force,
                    data = encoded,
                    operationId = operationId
                )
            )
            when (outcome) {
                is PushOutcome.Applied -> {
                    val resolved = resolvedView(outcome.stream, newDoc)
                    PushExecution(outcome, ConflictResolutionResult.Applied(resolved))
                }
                is PushOutcome.Ignored -> {
                    // Should only happen when the base already holds an equal
                    // or newer snapshot; keep the persisted record aligned.
                    restoreRecord(appId, atenaId, previous)
                    val stream = outcome.stream
                    val doc = ConflictEngine.documentFor(
                        decodeStream(stream.data, stream.deleted),
                        stream
                    )
                    PushExecution(
                        outcome,
                        if (doc != null) ConflictResolutionResult.Applied(resolvedView(stream, doc))
                        else ConflictResolutionResult.Failed("local write was ignored", stream = stream)
                    )
                }
                is PushOutcome.Conflict -> {
                    restoreRecord(appId, atenaId, previous)
                    PushExecution(
                        outcome,
                        ConflictResolutionResult.Failed(outcome.reason, stream = outcome.stream)
                    )
                }
                PushOutcome.TooLarge -> {
                    restoreRecord(appId, atenaId, previous)
                    PushExecution(outcome, ConflictResolutionResult.Failed("snapshot too large"))
                }
                PushOutcome.Invalid -> {
                    restoreRecord(appId, atenaId, previous)
                    PushExecution(outcome, ConflictResolutionResult.Failed("invalid snapshot"))
                }
                PushOutcome.InvalidSecureEnvelope -> {
                    restoreRecord(appId, atenaId, previous)
                    PushExecution(outcome, ConflictResolutionResult.Failed("invalid secure envelope"))
                }
            }
        }
    }

    // --- Logical tombstone ----------------------------------------------

    private fun executeDelete(appId: String, atenaId: String, version: Long?): Pair<AppStreamDto?, ConflictResolutionResult?> {
        return synchronized(lock) {
            val currentDto = base.read(appId, atenaId)
                ?: return@synchronized (null to ConflictResolutionResult.Failed("stream not found"))
            val record = loadRecord(appId, atenaId)
            val doc = loadLocalDocument(appId, atenaId, currentDto, record)
                ?: return@synchronized (null to ConflictResolutionResult.Failed(
                    "could not decode local stream", stream = currentDto
                ))
            if (doc.active.deleted) {
                return@synchronized (resolvedView(currentDto, doc) to ConflictResolutionResult.Applied(resolvedView(currentDto, doc)))
            }
            val contract = currentDto.contract.ifEmpty { record?.contract.orEmpty() }
            val policy = effectiveLocalPolicy(appId, contract, doc)
            val origin = deviceId.ifBlank { doc.active.originDeviceId.ifEmpty { "local" } }
            val newDoc = ConflictEngine.createLocalDocument(
                current = doc,
                value = null,
                deleted = true,
                requestedUpdatedAt = version ?: clock(),
                originDeviceId = origin,
                policy = policy.copy(policyVersion = maxOf(policy.policyVersion, doc.policyVersion)),
                operationId = ""
            )
            val previous = record
            val newRecord = ConflictRecord(
                appId = appId,
                atenaId = atenaId,
                contract = contract,
                document = newDoc,
                appliedOperationIds = boundedOps(record?.appliedOperationIds.orEmpty(), newDoc.active.operationId),
                policyVersion = maxOf(policy.policyVersion, doc.policyVersion),
                updatedAt = clock()
            )
            if (!persistRecord(appId, atenaId, newRecord, previous)) {
                return@synchronized (null to ConflictResolutionResult.Failed(
                    "could not persist tombstone metadata", persistence = true, stream = resolvedView(currentDto, doc)
                ))
            }
            if (!Identifiers.contract(contract)) {
                restoreRecord(appId, atenaId, previous)
                return@synchronized (null to ConflictResolutionResult.Failed("invalid contract", stream = resolvedView(currentDto, doc)))
            }
            val outcome = base.push(
                appId,
                atenaId,
                AppStreamPushRequest(
                    contract = contract,
                    updatedAt = newDoc.active.updatedAt,
                    originDeviceId = newDoc.active.originDeviceId,
                    data = ConflictEnvelopeCodec.encode(newDoc, cipher),
                    operationId = newDoc.active.operationId
                )
            )
            if (outcome !is PushOutcome.Applied) {
                restoreRecord(appId, atenaId, previous)
                return@synchronized (null to ConflictResolutionResult.Failed(
                    "could not persist tombstone", persistence = true, stream = resolvedView(currentDto, doc)
                ))
            }
            val resolved = resolvedView(rawDtoFor(currentDto, newDoc, contract), newDoc)
            resolved to ConflictResolutionResult.Applied(resolved)
        }
    }

    // --- Remote apply -----------------------------------------------------

    private fun executeApplyRemote(remote: AppStreamDto): Pair<Boolean, ConflictResolutionResult?> {
        return synchronized(lock) {
            val remoteDecoded = decodeStream(remote.data, remote.deleted)
            val remoteDoc = when (val decoded = remoteDecoded) {
                is DecodedStream.Undecodable -> {
                    log.warn("remote stream {}/{} undecodable: {}", remote.appId, remote.atenaId, decoded.reason)
                    return@synchronized (false to ConflictResolutionResult.Failed(
                        "cannot decode remote stream: ${decoded.reason}", stream = remote
                    ))
                }
                is DecodedStream.Document -> decoded.document
                is DecodedStream.Legacy -> ConflictEngine.documentFor(decoded, remote)!!
            }
            val currentDto = base.read(remote.appId, remote.atenaId)
            val record = loadRecord(remote.appId, remote.atenaId)

            // First contact: keep legacy raw payloads untouched for backwards
            // compatibility; conflict-aware envelopes are stored as-is.
            if (currentDto == null) {
                val previous = record
                val newRecord = ConflictRecord(
                    appId = remote.appId,
                    atenaId = remote.atenaId,
                    contract = remote.contract,
                    document = remoteDoc,
                    appliedOperationIds = record?.appliedOperationIds.orEmpty(),
                    policyVersion = maxOf(remoteDoc.policyVersion, record?.policyVersion ?: 1),
                    updatedAt = clock()
                )
                if (!persistRecord(remote.appId, remote.atenaId, newRecord, previous)) {
                    return@synchronized (false to ConflictResolutionResult.Failed(
                        "could not persist remote stream metadata",
                        persistence = true,
                        stream = remote
                    ))
                }
                val changed = base.applyRemote(remote)
                if (!changed) {
                    restoreRecord(remote.appId, remote.atenaId, previous)
                    return@synchronized (false to ConflictResolutionResult.Failed(
                        "could not persist remote stream", persistence = true, stream = remote
                    ))
                }
                val resolved = resolvedView(remote, remoteDoc)
                return@synchronized (true to ConflictResolutionResult.Applied(resolved))
            }

            val currentIsEnvelope = ConflictEnvelopeCodec.isEnvelope(currentDto.data)
            val remoteIsEnvelope = ConflictEnvelopeCodec.isEnvelope(remote.data)
            val contract = remote.contract.ifEmpty { currentDto.contract }
            val policy = policies().policyFor(remote.appId, contract)
            val currentDecoded = decodeStream(currentDto.data, currentDto.deleted)
            val currentDoc = when (currentDecoded) {
                is DecodedStream.Undecodable -> return@synchronized (false to ConflictResolutionResult.Failed(
                    "cannot decode local stream: ${currentDecoded.reason}", stream = currentDto
                ))
                else -> {
                    val baseDoc = ConflictEngine.documentFor(currentDecoded, currentDto)!!
                    combineLocalDocuments(remote.appId, contract, baseDoc, record?.document)
                }
            } ?: return@synchronized (false to ConflictResolutionResult.Failed(
                "cannot decode local stream", stream = currentDto
            ))

            // Two legacy raw snapshots keep the old pure-LWW wire behaviour.
            if (!currentIsEnvelope && !remoteIsEnvelope) {
                val previous = record
                val newRecord = ConflictRecord(
                    appId = remote.appId,
                    atenaId = remote.atenaId,
                    contract = contract,
                    document = remoteDoc,
                    appliedOperationIds = record?.appliedOperationIds.orEmpty(),
                    policyVersion = record?.policyVersion ?: 1,
                    updatedAt = clock()
                )
                if (!persistRecord(remote.appId, remote.atenaId, newRecord, previous)) {
                    return@synchronized (false to ConflictResolutionResult.Failed(
                        "could not persist remote stream metadata",
                        persistence = true,
                        stream = resolvedView(currentDto, currentDoc)
                    ))
                }
                val changed = base.applyRemote(remote)
                if (!changed) restoreRecord(remote.appId, remote.atenaId, previous)
                return@synchronized (changed to if (changed) {
                    ConflictResolutionResult.Applied(resolvedView(remote, remoteDoc))
                } else null)
            }

            val outcome = try {
                ConflictEngine.resolve(
                    appId = remote.appId,
                    atenaId = remote.atenaId,
                    contract = contract,
                    localDto = currentDto,
                    localDoc = currentDoc,
                    remoteDto = remote,
                    remoteDoc = remoteDoc,
                    localPolicy = policy,
                    resolvers = resolvers(),
                    crdtType = crdtContracts()[contract],
                    now = clock()
                )
            } catch (error: ResolutionException) {
                return@synchronized (false to ConflictResolutionResult.Failed(
                    error.message ?: "resolution failed",
                    stream = resolvedView(currentDto, currentDoc)
                ))
            } catch (error: Throwable) {
                return@synchronized (false to ConflictResolutionResult.Failed(
                    error.message ?: "resolution failed",
                    stream = resolvedView(currentDto, currentDoc)
                ))
            }

            if (outcome.action == MergeAction.KEEP_LOCAL) {
                return@synchronized (false to null)
            }
            val newDoc = outcome.document
            val effectivePolicy = policy.copy(
                policyVersion = maxOf(policy.policyVersion, newDoc.policyVersion)
            )
            val previous = record
            val newRecord = ConflictRecord(
                appId = remote.appId,
                atenaId = remote.atenaId,
                contract = contract,
                document = newDoc,
                appliedOperationIds = record?.appliedOperationIds.orEmpty(),
                policyVersion = maxOf(effectivePolicy.policyVersion, record?.policyVersion ?: 1),
                updatedAt = clock()
            )
            if (!persistRecord(remote.appId, remote.atenaId, newRecord, previous)) {
                return@synchronized (false to ConflictResolutionResult.Failed(
                    "could not persist conflict resolution",
                    persistence = true,
                    stream = resolvedView(currentDto, currentDoc)
                ))
            }
            val written = writeDocument(remote.appId, remote.atenaId, contract, newDoc, currentDto)
            if (!written) {
                restoreRecord(remote.appId, remote.atenaId, previous)
                return@synchronized (false to ConflictResolutionResult.Failed(
                    "could not persist resolved stream",
                    persistence = true,
                    stream = resolvedView(currentDto, currentDoc)
                ))
            }
            val resolved = resolvedView(rawDtoFor(currentDto, newDoc, contract), newDoc)
            val result = when (val resolution = outcome.resolution) {
                null -> ConflictResolutionResult.Applied(resolved)
                is ResolutionDescriptor.Auto -> ConflictResolutionResult.AutoResolved(
                    stream = resolved,
                    method = resolution.method,
                    mergedFields = resolution.mergedFields,
                    preservedVersions = resolution.preserved.map { it.toInfo() }
                )
                is ResolutionDescriptor.Preserved -> ConflictResolutionResult.ConflictPreserved(
                    stream = resolved,
                    conflictId = resolution.conflictId,
                    preservedVersions = resolution.preserved.map { it.toInfo() },
                    reason = resolution.reason
                )
                is ResolutionDescriptor.Manual -> ConflictResolutionResult.ManualResolutionRequired(
                    stream = resolved,
                    conflictId = resolution.conflictId,
                    fields = resolution.fields,
                    preservedVersions = resolution.preserved.map { it.toInfo() },
                    activeVersion = newDoc.active.toInfo()
                )
            }
            true to result
        }
    }

    // --- Persistence / document helpers ----------------------------------

    private fun loadRecord(appId: String, atenaId: String): ConflictRecord? =
        runCatching { conflictStore.load(appId, atenaId) }.onFailure {
            log.warn("could not load conflict record {}/{}: {}", appId, atenaId, it.message)
        }.getOrNull()

    /** Persists before the stream write; a failure leaves the old record. */
    private fun persistRecord(
        appId: String,
        atenaId: String,
        record: ConflictRecord,
        previous: ConflictRecord?
    ): Boolean = try {
        conflictStore.save(appId, atenaId, record)
        true
    } catch (error: Throwable) {
        log.warn("conflict persistence failed for {}/{}: {}", appId, atenaId, error.message)
        restoreRecord(appId, atenaId, previous)
        false
    }

    private fun restoreRecord(appId: String, atenaId: String, previous: ConflictRecord?) {
        runCatching {
            if (previous == null) conflictStore.delete(appId, atenaId)
            else conflictStore.save(appId, atenaId, previous)
        }
    }

    /**
     * Loads the local document, recovering versions from the durable conflict
     * record if a restart happened between conflict persistence and the stream
     * write. Never drops versions already persisted.
     */
    private fun loadLocalDocument(
        appId: String,
        atenaId: String,
        dto: AppStreamDto?,
        record: ConflictRecord?
    ): ConflictDocument? {
        val baseDoc = dto?.let { d ->
            when (val decoded = decodeStream(d.data, d.deleted)) {
                is DecodedStream.Undecodable -> return null
                else -> ConflictEngine.documentFor(decoded, d)!!
            }
        }
        val recordDoc = record?.document
        val contract = dto?.contract?.ifEmpty { null } ?: record?.contract ?: ""
        return combineLocalDocuments(appId, contract, baseDoc, recordDoc)
    }

    /**
     * A device configured with an older policy must never lower the
     * guarantees of a document written under a newer policy version: it keeps
     * the stricter level and the higher version for local edits too.
     */
    private fun effectiveLocalPolicy(appId: String, contract: String, doc: ConflictDocument?): ConflictPolicy {
        val configured = policies().policyFor(appId, contract)
        if (doc == null || doc.policyVersion <= configured.policyVersion) return configured
        val docLevel = listOf(
            ConflictLevel.parse(doc.policyLevel),
            doc.active.level(),
            doc.history.maxOfOrNull { it.level() } ?: ConflictLevel.MINIMAL
        ).maxByOrNull { it.ordinal } ?: ConflictLevel.MINIMAL
        return configured.copy(
            level = ConflictPolicyRegistry.maxLevel(configured.level, docLevel),
            policyVersion = doc.policyVersion
        )
    }

    private fun decodeStream(data: JsonElement?, deleted: Boolean): DecodedStream =
        ConflictEnvelopeCodec.decode(data, cipher)
            ?: DecodedStream.Legacy(data ?: JsonNull, deleted)

    private fun combineLocalDocuments(
        appId: String,
        contract: String,
        baseDoc: ConflictDocument?,
        recordDoc: ConflictDocument?
    ): ConflictDocument? {
        if (baseDoc == null) return recordDoc
        if (recordDoc == null) return baseDoc
        val chosenActive = when {
            baseDoc.active.versionId == recordDoc.active.versionId ->
                if (ConflictEngine.compareVersions(recordDoc.active, baseDoc.active) > 0) recordDoc.active else baseDoc.active
            recordDoc.active.clock.relation(baseDoc.active.clock) == CausalRelation.DOMINATES -> recordDoc.active
            else -> baseDoc.active
        }
        val chosenOwner = if (chosenActive.versionId == recordDoc.active.versionId) recordDoc else baseDoc
        val versions = LinkedHashMap<String, ConflictVersion>()
        fun add(v: ConflictVersion) {
            val existing = versions[v.versionId]
            versions[v.versionId] = if (existing == null) {
                v
            } else {
                val better = if (ConflictEngine.compareVersions(v, existing) > 0) v else existing
                better.copy(
                    value = v.value ?: existing.value,
                    preservedReason = when {
                        existing.preservedReason.startsWith("manual") -> existing.preservedReason
                        v.preservedReason.startsWith("manual") -> v.preservedReason
                        existing.preservedReason.isNotEmpty() -> existing.preservedReason
                        else -> v.preservedReason
                    }
                )
            }
        }
        add(baseDoc.active)
        add(recordDoc.active)
        baseDoc.history.forEach(::add)
        recordDoc.history.forEach(::add)
        versions.remove(chosenActive.versionId)
        val policy = policies().policyFor(appId, contract)
        val history = ConflictEngine.compactHistory(
            versions.values,
            chosenActive.versionId,
            policy,
            protectConflicts = false
        )
        return chosenOwner.copy(
            active = chosenActive,
            history = history
        )
    }

    private fun writeDocument(
        appId: String,
        atenaId: String,
        contract: String,
        doc: ConflictDocument,
        previousDto: AppStreamDto?
    ): Boolean {
        val dto = rawDtoFor(previousDto, doc, contract)
        if (base.applyRemote(dto)) return true
        val outcome = base.push(
            appId,
            atenaId,
            AppStreamPushRequest(
                contract = contract,
                updatedAt = doc.active.updatedAt,
                originDeviceId = doc.active.originDeviceId,
                force = true,
                data = dto.data,
                operationId = doc.active.operationId
            )
        )
        return outcome is PushOutcome.Applied
    }

    private fun rawDtoFor(previous: AppStreamDto?, doc: ConflictDocument, contract: String): AppStreamDto =
        (previous ?: baseDtoFor(
            appId = "",
            atenaId = "",
            contract = contract,
            doc = doc
        )).copy(
            contract = contract,
            updatedAt = doc.active.updatedAt,
            originDeviceId = doc.active.originDeviceId,
            deleted = false,
            data = ConflictEnvelopeCodec.encode(doc, cipher)
        )

    private fun baseDtoFor(appId: String, atenaId: String, contract: String, doc: ConflictDocument): AppStreamDto =
        AppStreamDto(
            appId = appId,
            atenaId = atenaId,
            contract = contract,
            revision = 0L,
            updatedAt = doc.active.updatedAt,
            originDeviceId = doc.active.originDeviceId,
            deleted = false,
            data = ConflictEnvelopeCodec.encode(doc, cipher)
        )

    /** Application-facing DTO with the active value unwrapped. */
    private fun resolvedView(dto: AppStreamDto, doc: ConflictDocument): AppStreamDto {
        val active = doc.active
        val base = if (dto.contract.isEmpty() && doc.format > 0) dto.copy(contract = dto.contract) else dto
        return base.copy(
            updatedAt = active.updatedAt,
            originDeviceId = active.originDeviceId.ifEmpty { dto.originDeviceId },
            deleted = active.deleted,
            data = if (active.deleted) null else active.value
        )
    }

    private fun outcomeToResult(outcome: PushOutcome, appId: String, atenaId: String): ConflictResolutionResult =
        when (outcome) {
            is PushOutcome.Applied -> {
                val resolved = resolvedStream(appId, atenaId) ?: outcome.stream
                ConflictResolutionResult.Applied(resolved)
            }
            is PushOutcome.Ignored -> resolvedStream(appId, atenaId)?.let { ConflictResolutionResult.Applied(it) }
                ?: ConflictResolutionResult.Failed("local write was ignored", stream = outcome.stream)
            is PushOutcome.Conflict -> ConflictResolutionResult.Failed(outcome.reason, stream = outcome.stream)
            PushOutcome.TooLarge -> ConflictResolutionResult.Failed("snapshot too large")
            PushOutcome.Invalid -> ConflictResolutionResult.Failed("invalid snapshot")
            PushOutcome.InvalidSecureEnvelope -> ConflictResolutionResult.Failed("invalid secure envelope")
        }

    private fun boundedOps(existing: List<String>, operationId: String): List<String> {
        if (operationId.isEmpty()) return existing
        return (existing + operationId).distinct().takeLast(MAX_APPLIED_OPS)
    }

    private fun notifyResult(appId: String, atenaId: String, result: ConflictResolutionResult) {
        lastResults[key(appId, atenaId)] = result
        runCatching { onResult?.invoke(result) }.onFailure {
            log.warn("conflict listener failed: {}", it.message)
        }
    }

    private fun key(appId: String, atenaId: String): String = "$appId/$atenaId"

    companion object {
        const val MAX_APPLIED_OPS = 128
    }
}
