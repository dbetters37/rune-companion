package com.aicontrolcenter.device.brain

import com.aicontrolcenter.core.localbrain.LocalModelCatalogEntry
import com.aicontrolcenter.core.localbrain.LocalModelFile
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelSettings
import com.aicontrolcenter.core.localbrain.LocalModelStore
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import java.util.Locale

/**
 * The model files the app offers on "On this phone": two workers (the newest Qwen first, the smaller and quicker one
 * second) and the checker. Each file is pinned to one revision of its repository, with its exact size and SHA-256; a
 * download is offered only once every file's checksum matched.
 *
 * Windows: the engine keeps 16,384 tokens in mind for a worker and 8,192 for the checker; the app is told less
 * (20 % and 10 % less), because its own count of a request comes out lower than the engine's. All make tool calls in
 * their own format, which the engine turns into structured calls (stated, never guessed from the name).
 *
 * Memory ([LocalModelSettings.residentBytes], ESTIMATES): Qwen4 35B-A3B about 9.5 GB (measured on an x86 build machine
 * at a 16,384 window: 9.49 GB at its peak, with its 11.5 GB word-pattern table left on storage and read in pieces),
 * Gemma 4 E4B about 5.5 GB, Qwen3.5 4B about 3.3 GB. Nothing of this was measured on a phone. With 16 GB in the phone,
 * Qwen4 and the checker cannot be loaded together, so the host stops one before it loads the other.
 */
object OnPhoneCatalogue {
    private const val QWEN4_FIRST_BYTES = 9_752_076_384L
    private const val QWEN4_SECOND_BYTES = 11_520_258_240L

    /** "21.3 GB", in the phone's storage units (1 GB = 1,000,000,000 bytes), as the screen states sizes. */
    private fun gb(bytes: Long): String = String.format(Locale.ROOT, "%.1f GB", bytes / 1_000_000_000.0)

    /** The newest Qwen: two files, the second a large table the engine reads from storage in pieces. */
    val WORKER: LocalModelCatalogEntry = LocalModelCatalogEntry(
        id = LocalModelId("qwen4-35b-a3b-iq1s"),
        title = "Qwen4 35B-A3B (newest Qwen)",
        description = "The newest Qwen: reads, writes and uses the app's tools. Made by Alibaba's Qwen team. Not tried on a " +
            "phone yet. It is shrunk a lot to fit on a phone, so it can sometimes repeat itself.",
        suggestedRole = OnPhoneRole.WORKER,
        fileName = "Qwen4-35B-A3B-UD-IQ1_S-00001-of-00002.gguf",
        sizeBytes = QWEN4_FIRST_BYTES,
        sha256 = "83f6df72874c45d9340bb44a4de493a20484422035cb1c9b25cbf36d807a9a96",
        url = "https://huggingface.co/unsloth/Qwen4-35B-A3B-GGUF/resolve/85a51187d937d87d799be9a10fa30732ee31432c/UD-IQ1_S/Qwen4-35B-A3B-UD-IQ1_S-00001-of-00002.gguf",
        licenceName = "Apache 2.0",
        settings = LocalModelSettings(contextWindow = 16_384, answerCap = 2_048, windowMarginPercent = 20, residentBytes = 9_500_000_000),
        // The room asked for is what the download checks: every file and the spare room left free.
        note = "A ${gb(QWEN4_FIRST_BYTES + QWEN4_SECOND_BYTES)} download in two files, so it needs about " +
            "${gb(QWEN4_FIRST_BYTES + QWEN4_SECOND_BYTES + LocalModelStore.SPARE_BYTES)} of free room on the phone " +
            "(the download and about 1 GB to spare). It needs most of " +
            "the phone's memory, so the worker and the checker take turns: when the checker looks at a result, the worker " +
            "is stopped and started again afterwards, which makes reviews slower. It slows down a lot when other apps use " +
            "much memory.",
        moreFiles = listOf(
            LocalModelFile(
                fileName = "Qwen4-35B-A3B-UD-IQ1_S-00002-of-00002.gguf",
                sizeBytes = QWEN4_SECOND_BYTES,
                sha256 = "419b93856e79a6f2338160d98d3b6b75042c57786af92c3010405b7b808dc4b4",
                url = "https://huggingface.co/unsloth/Qwen4-35B-A3B-GGUF/resolve/85a51187d937d87d799be9a10fa30732ee31432c/UD-IQ1_S/Qwen4-35B-A3B-UD-IQ1_S-00002-of-00002.gguf",
            ),
        ),
    )

    /** The smaller worker: a quicker download that leaves room for the checker beside it. */
    val SMALL_WORKER: LocalModelCatalogEntry = LocalModelCatalogEntry(
        id = LocalModelId("qwen3.5-4b-q4km"),
        title = "Qwen3.5 4B",
        description = "A smaller worker: reads, writes and uses the app's tools. Made by Alibaba's Qwen team.",
        suggestedRole = OnPhoneRole.WORKER,
        fileName = "Qwen3.5-4B-Q4_K_M.gguf",
        sizeBytes = 2_740_937_888,
        sha256 = "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4",
        url = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/e87f176479d0855a907a41277aca2f8ee7a09523/Qwen3.5-4B-Q4_K_M.gguf",
        licenceName = "Apache 2.0",
        settings = LocalModelSettings(contextWindow = 16_384, answerCap = 2_048, windowMarginPercent = 20, residentBytes = 3_300_000_000),
        note = "Quicker to download (2.7 GB) and lighter on memory: the worker and the checker can stay loaded together. " +
            "Less capable than the newest Qwen.",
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
        settings = LocalModelSettings(contextWindow = 8_192, answerCap = 2_048, windowMarginPercent = 10, residentBytes = 5_500_000_000),
    )

    /** In the order the screen lists them: the suggested worker first. */
    val ENTRIES: List<LocalModelCatalogEntry> = listOf(WORKER, SMALL_WORKER, CHECKER)
}
