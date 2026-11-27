package com.cinchrt.shared.agent

/**
 * Stateful streaming parser that separates inline `<think>...</think>` and
 * `<|thought|>...<|/thought|>` blocks from answer text across arbitrary chunk boundaries.
 *
 * Partial prefixes of opening or closing tags are buffered until resolved so tag fragments
 * never flash in the UI, and [finish] flushes any incomplete buffered literal text without
 * dropping characters.
 */
class ThinkingStreamSplitter {

    data class SplitDelta(
        val thoughtText: String,
        val answerText: String,
        val isInsideThinking: Boolean
    )

    private val pending = StringBuilder()
    private var activeClosingTag: String? = null

    fun processChunk(chunk: String): SplitDelta {
        if (chunk.isEmpty()) {
            return SplitDelta(
                thoughtText = "",
                answerText = "",
                isInsideThinking = activeClosingTag != null
            )
        }

        pending.append(chunk)
        val thoughtOut = StringBuilder()
        val answerOut = StringBuilder()

        while (pending.isNotEmpty()) {
            val closingTag = activeClosingTag
            if (closingTag == null) {
                val ltIndex = pending.indexOf('<')
                if (ltIndex < 0) {
                    answerOut.append(pending)
                    pending.clear()
                    break
                }
                if (ltIndex > 0) {
                    answerOut.appendRange(pending, 0, ltIndex)
                    pending.deleteRange(0, ltIndex)
                }

                val matchedOpen = OPENING_TAGS.firstOrNull { (openTag, _) ->
                    pending.startsWith(openTag)
                }
                if (matchedOpen != null) {
                    pending.deleteRange(0, matchedOpen.first.length)
                    activeClosingTag = matchedOpen.second
                    continue
                }

                val isPrefixOfOpen = OPENING_TAGS.any { (openTag, _) ->
                    openTag.startsWith(pending)
                }
                if (isPrefixOfOpen) {
                    break
                }

                // Confirmed literal '<' that cannot start any opening tag.
                answerOut.append(pending[0])
                pending.deleteAt(0)
            } else {
                val ltIndex = pending.indexOf('<')
                if (ltIndex < 0) {
                    thoughtOut.append(pending)
                    pending.clear()
                    break
                }
                if (ltIndex > 0) {
                    thoughtOut.appendRange(pending, 0, ltIndex)
                    pending.deleteRange(0, ltIndex)
                }

                if (pending.startsWith(closingTag)) {
                    pending.deleteRange(0, closingTag.length)
                    activeClosingTag = null
                    continue
                }

                if (closingTag.startsWith(pending)) {
                    break
                }

                // Confirmed literal '<' inside thinking block.
                thoughtOut.append(pending[0])
                pending.deleteAt(0)
            }
        }

        return SplitDelta(
            thoughtText = thoughtOut.toString(),
            answerText = answerOut.toString(),
            isInsideThinking = activeClosingTag != null
        )
    }

    fun finish(): SplitDelta {
        if (pending.isEmpty()) {
            activeClosingTag = null
            return SplitDelta(
                thoughtText = "",
                answerText = "",
                isInsideThinking = false
            )
        }

        val remainder = pending.toString()
        pending.clear()
        val wasThinking = activeClosingTag != null
        activeClosingTag = null
        return if (wasThinking) {
            SplitDelta(
                thoughtText = remainder,
                answerText = "",
                isInsideThinking = false
            )
        } else {
            SplitDelta(
                thoughtText = "",
                answerText = remainder,
                isInsideThinking = false
            )
        }
    }

    private fun StringBuilder.startsWith(prefix: String): Boolean {
        if (length < prefix.length) return false
        for (i in prefix.indices) {
            if (this[i] != prefix[i]) return false
        }
        return true
    }

    private fun String.startsWith(prefix: StringBuilder): Boolean {
        if (length < prefix.length) return false
        for (i in 0 until prefix.length) {
            if (this[i] != prefix[i]) return false
        }
        return true
    }

    private companion object {
        val OPENING_TAGS = listOf(
            "<think>" to "</think>",
            "<|thought|>" to "<|/thought|>"
        )
    }
}
