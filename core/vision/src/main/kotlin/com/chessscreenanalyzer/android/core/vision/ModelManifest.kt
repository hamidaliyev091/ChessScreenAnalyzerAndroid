package com.chessscreenanalyzer.android.core.vision

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ModelEntryManifest(
    val file: String,
    val format: String = "FP32",
    @SerialName("size_bytes")
    val sizeBytes: Long = 0L,
    val sha256: String = "",
    @SerialName("source_fp32_size_bytes")
    val sourceFp32SizeBytes: Long = 0L,
    @SerialName("source_fp32_sha256")
    val sourceFp32Sha256: String = "",
)

@Serializable
data class ModelsManifest(
    @SerialName("schema_version")
    val schemaVersion: Int = 1,
    @SerialName("generated_at_utc")
    val generatedAtUtc: String = "",
    @SerialName("selected_format")
    val selectedFormat: String = "FP32",
    @SerialName("gate_passed")
    val gatePassed: Boolean = false,
    val models: Map<String, ModelEntryManifest> = emptyMap(),
)
