package io.github.kvmy666.duostatusbar.settings

import java.security.MessageDigest
import java.util.Locale

/**
 * R37: a dedup key for a report, so the developer can tell two reports with the same facts apart from
 * a duplicate. The key is the first 16 lowercase hex characters of SHA-256 over newline-joined stable
 * inputs — never the raw model or problem text, only a digest of it.
 */
internal object ReportDedup {

    /**
     * The automatic key: version, model, the sorted problem fingerprints and the baseline version.
     * Sorting makes the key independent of detection order.
     */
    fun automatic(
        versionName: String,
        model: String,
        fingerprints: List<String>,
        baselineVersion: Int
    ): String {
        val sorted = fingerprints.map { it.trim() }.filter { it.isNotEmpty() }.sorted()
        return hash(
            listOf(
                "auto",
                versionName,
                model,
                sorted.joinToString(","),
                baselineVersion.toString()
            )
        )
    }

    /**
     * The manual key: version, model, category and a digest of the trimmed problem text. The problem
     * text itself never appears; only its hash is an input.
     */
    fun manual(
        versionName: String,
        model: String,
        category: String,
        problemText: String
    ): String = hash(
        listOf(
            "manual",
            versionName,
            model,
            category.trim(),
            sha256Hex(problemText.trim())
        )
    )

    private fun hash(inputs: List<String>): String =
        sha256Hex(inputs.joinToString("\n")).take(16)

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
}
