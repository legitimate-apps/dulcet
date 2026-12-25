package com.legitimateapps.dulcet.core

import kotlin.time.Duration.Companion.seconds

public enum class AudioContainer {
    Mp3,
    Mp4,
    Wav,
    Flac,
    Ogg,
    AdtsAac,

    /** A format with a name none of the players knows, such as WavPack: a song in it always comes converted. */
    Other,
}

/** What a player can be handed. */
internal val PLAYABLE_CONTAINERS: List<AudioContainer> = AudioContainer.entries - AudioContainer.Other

/** The format a server names for a song by its file's suffix or its content type. Null where it names none. */
internal fun audioContainerOf(suffix: String?, contentType: String?): AudioContainer? {
    when (suffix?.lowercase()) {
        "mp3" -> return AudioContainer.Mp3
        "mp4", "m4a" -> return AudioContainer.Mp4
        "wav", "wave" -> return AudioContainer.Wav
        "flac" -> return AudioContainer.Flac
        "ogg", "oga", "opus" -> return AudioContainer.Ogg
        "aac", "adts" -> return AudioContainer.AdtsAac
    }
    return when (contentType?.substringBefore(';')?.trim()?.lowercase()) {
        "audio/mpeg", "audio/mp3" -> AudioContainer.Mp3
        "audio/mp4", "audio/x-m4a", "audio/m4a" -> AudioContainer.Mp4
        "audio/wav", "audio/wave", "audio/x-wav" -> AudioContainer.Wav
        "audio/flac", "audio/x-flac" -> AudioContainer.Flac
        "audio/ogg", "application/ogg" -> AudioContainer.Ogg
        "audio/aac", "audio/aacp" -> AudioContainer.AdtsAac
        else -> AudioContainer.Other.takeUnless { suffix.isNullOrBlank() && contentType.isNullOrBlank() }
    }
}

public enum class ObservedPlaybackContentType {
    Missing,
    AudioMpeg,
    AudioMp4,
    AudioM4a,
    AudioWav,
    AudioFlac,
    AudioOgg,
    ApplicationOgg,
    AudioAac,
    ApplicationOctetStream,
    Other,
}

public enum class PlaybackErrorResponseShape {
    EnvelopeAtSuccess,
    BareHttpError,
    EnvelopeAtHttpError,
    MalformedEnvelope,
    UnexpectedSuccessfulPayload,
}

/**
 * A server-declared response length. The variants deliberately expose differently named values so
 * a caller must branch on exactness before using one as an integrity boundary.
 */
public sealed interface PlaybackContentLength {
    public data class Exact(val byteCount: Long) : PlaybackContentLength {
        init {
            require(byteCount >= 0)
        }
    }

    public data class Estimated(val estimatedByteCount: Long) : PlaybackContentLength {
        init {
            require(estimatedByteCount >= 0)
        }
    }
}

public sealed interface PlaybackStreamValidationResult {
    data class Audio(
        val container: AudioContainer,
        val contentLength: PlaybackContentLength?,
        val supportsByteRanges: Boolean,
    ) : PlaybackStreamValidationResult

    data class Failure(
        /** Status-derived when status carries retry semantics; otherwise the presentation error. */
        val error: DomainError,
        /** Envelope-derived when available, so status and envelope are never collapsed. */
        val presentationError: DomainError,
        val shape: PlaybackErrorResponseShape,
        val statusCode: Int,
        val envelopeCode: Int?,
    ) : PlaybackStreamValidationResult
}

internal object PlaybackStreamValidator {
    /**
     * Validates [response] as any one of [acceptedContainers], in order, and answers the first that
     * passes in full — content type, signature and length, exactly as for a single container
     * (trap 4); the result's [PlaybackStreamValidationResult.Audio.container] records which one
     * arrived. A response that passes as none answers the first container's failure. Used where a
     * hint may be ignored: a legacy `format` hint the server may answer with the original file
     * (spec §12.5).
     */
    fun validate(
        response: AuthenticatedEndpointResponse,
        acceptedContainers: List<AudioContainer>,
        requiresAudioSignature: Boolean = true,
        totalBodyLength: Long = response.body.size.toLong(),
    ): PlaybackStreamValidationResult {
        require(acceptedContainers.isNotEmpty()) { "at least one container is accepted" }
        var first: PlaybackStreamValidationResult? = null
        for (container in acceptedContainers.distinct()) {
            val result = validate(response, container, requiresAudioSignature, totalBodyLength)
            if (result is PlaybackStreamValidationResult.Audio) return result
            if (first == null) first = result
        }
        return checkNotNull(first)
    }

    fun validate(
        response: AuthenticatedEndpointResponse,
        expectedContainer: AudioContainer,
        requiresAudioSignature: Boolean = true,
        /**
         * The length of the whole body when [response] carries only its leading bytes: a download
         * is validated from a bounded prefix of its file plus the file's on-disk length, never by
         * reading the file whole (spec §14.5). Defaults to the carried body, which is then all of it.
         */
        totalBodyLength: Long = response.body.size.toLong(),
    ): PlaybackStreamValidationResult {
        val envelope = response.body.inspectSubsonicBinaryEnvelope()
        val statusIsSuccess = response.statusCode in 200..299
        if (envelope is SubsonicBinaryEnvelopeInspection.Error) {
            val presentationError = AccountConnectionContract.mapSubsonicError(
                code = envelope.code,
                message = "",
                requestUrl = response.redactedUrl,
            )
            val decisionError = if (response.statusCode == TOO_MANY_REQUESTS) {
                DomainError.Server.Busy(parseRetryAfterSeconds(response.headers.retryAfter))
            } else {
                presentationError
            }
            return PlaybackStreamValidationResult.Failure(
                error = decisionError,
                presentationError = presentationError,
                shape = if (statusIsSuccess) {
                    PlaybackErrorResponseShape.EnvelopeAtSuccess
                } else {
                    PlaybackErrorResponseShape.EnvelopeAtHttpError
                },
                statusCode = response.statusCode,
                envelopeCode = envelope.code,
            )
        }
        if (envelope is SubsonicBinaryEnvelopeInspection.Malformed) {
            val error = statusError(response) ?: DomainError.Protocol.MalformedEnvelope
            return PlaybackStreamValidationResult.Failure(
                error = error,
                presentationError = DomainError.Protocol.MalformedEnvelope,
                shape = PlaybackErrorResponseShape.MalformedEnvelope,
                statusCode = response.statusCode,
                envelopeCode = null,
            )
        }
        if (!statusIsSuccess) {
            val error = statusError(response) ?: DomainError.Server.Unknown(response.statusCode)
            return PlaybackStreamValidationResult.Failure(
                error = error,
                presentationError = error,
                shape = PlaybackErrorResponseShape.BareHttpError,
                statusCode = response.statusCode,
                envelopeCode = null,
            )
        }

        if (envelope is SubsonicBinaryEnvelopeInspection.Unknown) {
            return unexpectedSuccessfulPayload(response, DomainError.Protocol.UnexpectedBinary)
        }

        val rule = AUDIO_SIGNATURE_RULES.getValue(expectedContainer)
        val observedContentType = response.headers.contentType.toObservedPlaybackContentType()
        if (observedContentType !in rule.acceptedContentTypes) {
            val error = DomainError.Protocol.UnexpectedContentType(
                actual = observedContentType,
                expected = expectedContainer,
            )
            return unexpectedSuccessfulPayload(response, error)
        }
        if (
            response.body.isEmpty() ||
            (requiresAudioSignature &&
                (response.body.size < rule.minimumBytes || !rule.signatureMatches(response.body)))
        ) {
            return unexpectedSuccessfulPayload(response, DomainError.Protocol.UnexpectedBinary)
        }
        val declaredLength = response.headers.contentLength
        if (
            declaredLength is PlaybackContentLength.Exact &&
            response.statusCode != PARTIAL_CONTENT &&
            declaredLength.byteCount != totalBodyLength
        ) {
            return unexpectedSuccessfulPayload(response, DomainError.Protocol.UnexpectedBinary)
        }
        return PlaybackStreamValidationResult.Audio(
            container = expectedContainer,
            contentLength = response.headers.contentLength,
            supportsByteRanges = response.statusCode == PARTIAL_CONTENT ||
                response.headers.acceptRanges.equals("bytes", ignoreCase = true) ||
                response.headers.contentRange?.startsWith("bytes ", ignoreCase = true) == true,
        )
    }

    private fun unexpectedSuccessfulPayload(
        response: AuthenticatedEndpointResponse,
        error: DomainError,
    ): PlaybackStreamValidationResult.Failure = PlaybackStreamValidationResult.Failure(
        error = error,
        presentationError = error,
        shape = PlaybackErrorResponseShape.UnexpectedSuccessfulPayload,
        statusCode = response.statusCode,
        envelopeCode = null,
    )

    private fun statusError(response: AuthenticatedEndpointResponse): DomainError? = when (
        response.statusCode
    ) {
        TOO_MANY_REQUESTS -> DomainError.Server.Busy(parseRetryAfterSeconds(response.headers.retryAfter))
        401 -> DomainError.Auth.InvalidCredentials
        403 -> DomainError.Auth.Forbidden
        else -> response.statusCode.takeIf { it.isGatewayStatus }?.let { DomainError.Server.HttpStatus(it) }
    }

    private const val PARTIAL_CONTENT = 206
    private const val TOO_MANY_REQUESTS = 429
}

/**
 * A `Retry-After` in delta-seconds, the only form Dulcet reads; null when absent or unreadable. A
 * value beyond [RETRY_AFTER_CEILING_SECONDS] reads as that ceiling: `Server.Busy` holds only a
 * finite interval, and a value too large for one — `Long.MAX_VALUE` seconds saturates to an infinite
 * `Duration`, whose `Busy` throws — must not turn a server's answer into a failure of the device.
 */
internal fun parseRetryAfterSeconds(value: String?) = value
    ?.trim()
    ?.toLongOrNull()
    ?.takeIf { it >= 0 }
    ?.coerceAtMost(RETRY_AFTER_CEILING_SECONDS)
    ?.seconds

/** One day: longer than any wait a client honours; the library flushes cap theirs far lower. */
internal const val RETRY_AFTER_CEILING_SECONDS = 86_400L

private data class AudioSignatureRule(
    val acceptedContentTypes: Set<ObservedPlaybackContentType>,
    val minimumBytes: Int,
    val signatureMatches: (ByteArray) -> Boolean,
)

private val BINARY_COMPATIBLE = setOf(ObservedPlaybackContentType.ApplicationOctetStream)
private val AUDIO_SIGNATURE_RULES = mapOf(
    AudioContainer.Mp3 to AudioSignatureRule(
        acceptedContentTypes = BINARY_COMPATIBLE + ObservedPlaybackContentType.AudioMpeg,
        minimumBytes = 3,
        signatureMatches = ByteArray::hasMp3Signature,
    ),
    AudioContainer.Mp4 to AudioSignatureRule(
        acceptedContentTypes = BINARY_COMPATIBLE + setOf(
            ObservedPlaybackContentType.AudioMp4,
            ObservedPlaybackContentType.AudioM4a,
        ),
        minimumBytes = 8,
        signatureMatches = { it.matchesAscii(4, "ftyp") },
    ),
    AudioContainer.Wav to AudioSignatureRule(
        acceptedContentTypes = BINARY_COMPATIBLE + ObservedPlaybackContentType.AudioWav,
        minimumBytes = 12,
        signatureMatches = { it.matchesAscii(0, "RIFF") && it.matchesAscii(8, "WAVE") },
    ),
    AudioContainer.Flac to AudioSignatureRule(
        acceptedContentTypes = BINARY_COMPATIBLE + ObservedPlaybackContentType.AudioFlac,
        minimumBytes = 4,
        signatureMatches = ByteArray::hasFlacSignature,
    ),
    AudioContainer.Ogg to AudioSignatureRule(
        acceptedContentTypes = BINARY_COMPATIBLE + setOf(
            ObservedPlaybackContentType.AudioOgg,
            ObservedPlaybackContentType.ApplicationOgg,
        ),
        minimumBytes = 4,
        signatureMatches = { it.matchesAscii(0, "OggS") },
    ),
    AudioContainer.AdtsAac to AudioSignatureRule(
        acceptedContentTypes = BINARY_COMPATIBLE + ObservedPlaybackContentType.AudioAac,
        minimumBytes = 2,
        signatureMatches = ByteArray::hasAdtsSignature,
    ),
)

private fun ByteArray.hasMp3Signature(): Boolean {
    if (matchesAscii(0, "ID3")) return true
    if (size < 4) return false
    val header = ((this[0].toInt() and 0xFF) shl 24) or
        ((this[1].toInt() and 0xFF) shl 16) or
        ((this[2].toInt() and 0xFF) shl 8) or
        (this[3].toInt() and 0xFF)
    val syncMatches = header and 0xFFE00000.toInt() == 0xFFE00000.toInt()
    val versionIsValid = header and 0x00180000 != 0x00080000
    val layerIsValid = header and 0x00060000 != 0
    val bitrateIndex = header ushr 12 and 0xF
    val sampleRateIndex = header ushr 10 and 0x3
    return syncMatches && versionIsValid && layerIsValid &&
        bitrateIndex !in setOf(0, 15) && sampleRateIndex != 3
}

private fun ByteArray.hasFlacSignature(): Boolean {
    if (matchesAscii(0, "fLaC")) return true
    val flacOffset = id3v2BlockLengthOrNull() ?: return false
    return matchesAscii(flacOffset, "fLaC")
}

private fun ByteArray.id3v2BlockLengthOrNull(): Int? {
    if (!matchesAscii(0, "ID3") || size < ID3_HEADER_LENGTH) return null
    val sizeBytes = (6..9).map { this[it].toInt() and 0xFF }
    if (sizeBytes.any { it and 0x80 != 0 }) return null
    val payloadLength = sizeBytes.fold(0) { total, byte -> (total shl 7) or byte }
    val footerLength = if (this[5].toInt() and ID3_FOOTER_FLAG != 0) ID3_FOOTER_LENGTH else 0
    val blockLength = ID3_HEADER_LENGTH + payloadLength + footerLength
    return blockLength.takeIf { it <= size }
}

/**
 * How many leading bytes the audio-signature check needs to see: the ID3v2 block plus the four bytes
 * of a signature after it when [this] opens with a readable ID3v2 header, otherwise 0. A prefix
 * shorter than this cannot show a FLAC signature that follows a large tag of embedded artwork.
 */
internal fun ByteArray.audioSignatureWindowBytes(): Long {
    if (!matchesAscii(0, "ID3") || size < ID3_HEADER_LENGTH) return 0
    val sizeBytes = (6..9).map { this[it].toInt() and 0xFF }
    if (sizeBytes.any { it and 0x80 != 0 }) return 0
    val payloadLength = sizeBytes.fold(0L) { total, byte -> (total shl 7) or byte.toLong() }
    val footerLength = if (this[5].toInt() and ID3_FOOTER_FLAG != 0) ID3_FOOTER_LENGTH else 0
    return ID3_HEADER_LENGTH + payloadLength + footerLength + SIGNATURE_AFTER_TAG_BYTES
}

private const val SIGNATURE_AFTER_TAG_BYTES = 4

private fun ByteArray.hasAdtsSignature(): Boolean {
    if (size < 2) return false
    val word = ((this[0].toInt() and 0xFF) shl 8) or (this[1].toInt() and 0xFF)
    return word and 0xFFF6 == 0xFFF0
}

private fun String?.toObservedPlaybackContentType(): ObservedPlaybackContentType {
    val mediaType = this?.substringBefore(';')?.trim()?.lowercase()
    return when (mediaType) {
        null, "" -> ObservedPlaybackContentType.Missing
        "audio/mpeg", "audio/mp3", "audio/x-mp3" -> ObservedPlaybackContentType.AudioMpeg
        "audio/mp4", "application/mp4" -> ObservedPlaybackContentType.AudioMp4
        "audio/m4a", "audio/x-m4a" -> ObservedPlaybackContentType.AudioM4a
        "audio/wav", "audio/wave", "audio/x-wav" -> ObservedPlaybackContentType.AudioWav
        "audio/flac", "audio/x-flac" -> ObservedPlaybackContentType.AudioFlac
        "audio/ogg" -> ObservedPlaybackContentType.AudioOgg
        "application/ogg" -> ObservedPlaybackContentType.ApplicationOgg
        "audio/aac", "audio/aacp", "audio/x-aac" -> ObservedPlaybackContentType.AudioAac
        "application/octet-stream" -> ObservedPlaybackContentType.ApplicationOctetStream
        else -> ObservedPlaybackContentType.Other
    }
}

private const val ID3_HEADER_LENGTH = 10
private const val ID3_FOOTER_LENGTH = 10
private const val ID3_FOOTER_FLAG = 0x10
