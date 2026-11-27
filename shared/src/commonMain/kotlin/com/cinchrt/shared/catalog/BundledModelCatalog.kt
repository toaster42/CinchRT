package com.cinchrt.shared.catalog

/**
 * Curated offline catalog of `.litertlm` coding models bundled with CinchRT.
 *
 * Includes primary mobile-viable 2B–9B models plus Gemma 4 26B A4B tagged as
 * [com.cinchrt.shared.model.ModelTier.EXPERIMENTAL_HIGH_RAM].
 */
object BundledModelCatalog {
    const val DefaultCatalogJson: String = """
[
  {
    "id": "gemma-4-e2b-it-int4",
    "displayName": "Gemma 4 E2B IT (INT4)",
    "parameterCountLabel": "2B",
    "quantization": "INT4",
    "fileSizeBytes": 2588147712,
    "estimatedRamMb": 2200,
    "sha256": "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
    "downloadUrl": "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
    "requiresHfToken": false,
    "tier": "PRIMARY_MOBILE",
    "supportedBackends": ["NPU", "GPU", "CPU"],
    "description": "Ultra-compact Gemma 4 E2B edge model tuned for fast on-device code snippets, quick explanations, and 6 GB+ phones."
  },
  {
    "id": "qwen-2.5-coder-3b-int4",
    "displayName": "Qwen 2.5 Coder 3B (INT8)",
    "parameterCountLabel": "3B",
    "quantization": "INT8",
    "fileSizeBytes": 3433083824,
    "estimatedRamMb": 3200,
    "sha256": "78d23da074383f52f852b945b8090870e6c9dded02a842f535ee3ccb9e2874f3",
    "downloadUrl": "https://huggingface.co/litert-community/Qwen2.5-Coder-3B-Instruct/resolve/main/Qwen2.5_Coder_3B_It.litertlm",
    "requiresHfToken": false,
    "tier": "PRIMARY_MOBILE",
    "supportedBackends": ["GPU", "CPU"],
    "description": "Ungated 3B coding specialist balancing strong syntax accuracy, structured JSON tool calls, and low latency."
  },
  {
    "id": "gemma-4-e4b-it-int4",
    "displayName": "Gemma 4 E4B IT (INT4)",
    "parameterCountLabel": "4B",
    "quantization": "INT4",
    "fileSizeBytes": 3659530240,
    "estimatedRamMb": 4200,
    "sha256": "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0",
    "downloadUrl": "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
    "requiresHfToken": false,
    "tier": "PRIMARY_MOBILE",
    "supportedBackends": ["NPU", "GPU", "CPU"],
    "description": "Balanced Gemma 4 E4B mobile model for multi-file reasoning and reliable structured JSON tool-call generation on 8 GB+ devices."
  },
  {
    "id": "qwen-3.5-9b-mixed-int4",
    "displayName": "Qwen 3.5 9B (Mixed INT4)",
    "parameterCountLabel": "9B",
    "quantization": "INT4",
    "fileSizeBytes": 6024806400,
    "estimatedRamMb": 7200,
    "sha256": "3a2d40298429842446b32719097d0d17a8fd12f45172687b9fea645608cde6a5",
    "downloadUrl": "https://huggingface.co/litert-community/Qwen3.5-9B/resolve/main/Qwen3.5-9B_mixed_int4_gpu_composite_v0190.litertlm",
    "requiresHfToken": false,
    "tier": "PRIMARY_MOBILE",
    "supportedBackends": ["GPU", "CPU"],
    "description": "High-capability 9B coding and reasoning model suited for 12 GB–16 GB flagship phones and foldables like Pixel Fold."
  },
  {
    "id": "gemma-4-26b-a4b-it-int4",
    "displayName": "Gemma 4 26B A4B IT (INT4)",
    "parameterCountLabel": "26B-A4B",
    "quantization": "INT4",
    "fileSizeBytes": 16391646836,
    "estimatedRamMb": 16384,
    "sha256": "9a321665dcac4ce322ffd974c2f0e2ddbc51c90a346fcae83c4d3470e698cd1d",
    "downloadUrl": "https://huggingface.co/litert-community/gemma-4-26B-A4B-it-litert-lm/resolve/main/gemma-4-26B-A4B-it-gpu.litertlm",
    "requiresHfToken": true,
    "tier": "EXPERIMENTAL_HIGH_RAM",
    "supportedBackends": ["GPU", "CPU"],
    "description": "Experimental 26B active-4B MoE model requiring high memory headroom (~16 GB); intended for 16 GB–24 GB+ devices with explicit RAM warning."
  }
]
"""
}
