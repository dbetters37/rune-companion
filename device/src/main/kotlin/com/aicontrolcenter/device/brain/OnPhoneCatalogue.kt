package com.aicontrolcenter.device.brain

import com.aicontrolcenter.core.localbrain.LocalModelCatalogEntry
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelSettings
import com.aicontrolcenter.core.localbrain.OnPhoneRole

/**
 * The model files the app offers on "On this phone": the worker and the checker. Each is one file pinned to one
 * revision of its repository, with its exact size and SHA-256; a download is offered only once its checksum matched.
 *
 * Windows: the engine keeps 16,384 tokens in mind for the worker and 8,192 for the checker; the app is told less
 * (20 % and 10 % less), because its own count of a request comes out lower than the engine's. Both make tool calls in
 * their own format, which the engine turns into structured calls (stated, never guessed from the name).
 */
object OnPhoneCatalogue {
    val WORKER: LocalModelCatalogEntry = LocalModelCatalogEntry(
        id = LocalModelId("qwen3.5-4b-q4km"),
        title = "Qwen3.5 4B",
        description = "Does the work: reads, writes and uses the app's tools. Made by Alibaba's Qwen team.",
        suggestedRole = OnPhoneRole.WORKER,
        fileName = "Qwen3.5-4B-Q4_K_M.gguf",
        sizeBytes = 2_740_937_888,
        sha256 = "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4",
        url = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/e87f176479d0855a907a41277aca2f8ee7a09523/Qwen3.5-4B-Q4_K_M.gguf",
        licenceName = "Apache 2.0",
        settings = LocalModelSettings(contextWindow = 16_384, answerCap = 2_048, windowMarginPercent = 20),
    )

    val CHECKER: LocalModelCatalogEntry = LocalModelCatalogEntry(
        id = LocalModelId("gemma-4-e4b-qat-q4"),
        title = "Gemma 4 E4B",
        description = "Checks the worker's results. A different model sees different mistakes. Made by Google.",
        suggestedRole = OnPhoneRole.CHECKER,
        fileName = "gemma-4-E4B_q4_0-it.gguf",
        sizeBytes = 5_154_941_280,
        sha256 = "676c35070db6dbe52f93e9c864ee0fba4eddea94b9c875d9cb10daff453fbaee",
        url = "https://huggingface.co/google/gemma-4-E4B-it-qat-q4_0-gguf/resolve/4b4a2c1d584be7264f87aac328a1bc739ce81b6c/gemma-4-E4B_q4_0-it.gguf",
        licenceName = "Apache 2.0",
        settings = LocalModelSettings(contextWindow = 8_192, answerCap = 2_048, windowMarginPercent = 10),
    )

    /** In the order the screen lists them. */
    val ENTRIES: List<LocalModelCatalogEntry> = listOf(WORKER, CHECKER)
}
