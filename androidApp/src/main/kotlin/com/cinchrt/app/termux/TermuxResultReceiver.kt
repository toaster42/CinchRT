package com.cinchrt.app.termux

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.cinchrt.shared.execution.CommandExecutionResult
import java.security.MessageDigest

/**
 * Non-exported broadcast receiver for Termux `RUN_COMMAND` callbacks.
 *
 * Validates both `executionId` and a per-execution constant-time `nonce` before atomically
 * removing the pending entry, preventing callback spoofing and replay attacks.
 */
class TermuxResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null) return
        if (intent.action != null && intent.action != ACTION_COMMAND_RESULT) return

        val executionId = intent.getStringExtra(EXTRA_EXECUTION_ID)
        val actualNonce = intent.getStringExtra(EXTRA_NONCE)
        if (executionId.isNullOrBlank() || actualNonce.isNullOrBlank()) return

        val pending = TermuxExecutionRegistry.get(executionId) ?: return
        val expectedBytes = pending.nonce.toByteArray(Charsets.UTF_8)
        val actualBytes = actualNonce.toByteArray(Charsets.UTF_8)
        if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
            return
        }

        if (!TermuxExecutionRegistry.remove(executionId, pending)) {
            return
        }

        val parsed = parseResultBundle(intent.getBundleExtra(EXTRA_RESULT_BUNDLE))
        pending.deferred.complete(parsed)
    }

    internal companion object {
        const val ACTION_COMMAND_RESULT = "com.cinchrt.app.termux.ACTION_COMMAND_RESULT"
        const val EXTRA_EXECUTION_ID = "com.cinchrt.app.termux.EXTRA_EXECUTION_ID"
        const val EXTRA_NONCE = "com.cinchrt.app.termux.EXTRA_NONCE"
        const val EXTRA_RESULT_BUNDLE = "result"

        const val BUNDLE_STDOUT = "stdout"
        const val BUNDLE_STDERR = "stderr"
        const val BUNDLE_EXIT_CODE = "exitCode"
        const val BUNDLE_ERR = "err"
        const val BUNDLE_ERRMSG = "errmsg"
        const val BUNDLE_STDOUT_ORIGINAL_LENGTH = "stdout_original_length"
        const val BUNDLE_STDERR_ORIGINAL_LENGTH = "stderr_original_length"

        internal fun parseResultBundle(bundle: Bundle?): CommandExecutionResult {
            if (bundle == null) {
                return CommandExecutionResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "",
                    internalErrorCode = 1,
                    internalErrorMessage = "Termux callback missing result bundle",
                )
            }

            val stdout = bundle.getString(BUNDLE_STDOUT) ?: ""
            val stderr = bundle.getString(BUNDLE_STDERR) ?: ""
            val exitCode = readIntExtra(bundle, BUNDLE_EXIT_CODE, defaultValue = -1)
            val err = readIntExtra(bundle, BUNDLE_ERR, defaultValue = -1)
            val errmsg = bundle.getString(BUNDLE_ERRMSG)

            val stdoutOriginalLength = readLengthExtra(
                bundle = bundle,
                key = BUNDLE_STDOUT_ORIGINAL_LENGTH,
                fallback = stdout.length,
            )
            val stderrOriginalLength = readLengthExtra(
                bundle = bundle,
                key = BUNDLE_STDERR_ORIGINAL_LENGTH,
                fallback = stderr.length,
            )

            return CommandExecutionResult(
                exitCode = exitCode,
                stdout = stdout,
                stderr = stderr,
                stdoutTruncated = stdoutOriginalLength > stdout.length,
                stderrTruncated = stderrOriginalLength > stderr.length,
                stdoutOriginalLength = stdoutOriginalLength,
                stderrOriginalLength = stderrOriginalLength,
                internalErrorCode = err,
                internalErrorMessage = errmsg,
            )
        }

        private fun readLongExtra(bundle: Bundle, key: String): Long? {
            if (!bundle.containsKey(key)) return null
            bundle.getString(key)?.trim()?.toLongOrNull()?.let { return it }

            val intLow = bundle.getInt(key, Int.MIN_VALUE)
            val intHigh = bundle.getInt(key, Int.MAX_VALUE)
            if (intLow == intHigh) {
                return intLow.toLong()
            }

            val longLow = bundle.getLong(key, Long.MIN_VALUE)
            val longHigh = bundle.getLong(key, Long.MAX_VALUE)
            if (longLow == longHigh) {
                return longLow
            }

            return null
        }

        private fun readIntExtra(bundle: Bundle, key: String, defaultValue: Int): Int {
            val parsed = readLongExtra(bundle, key) ?: return defaultValue
            return parsed.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        }

        private fun readLengthExtra(bundle: Bundle, key: String, fallback: Int): Int {
            val parsed = readLongExtra(bundle, key) ?: return fallback
            if (parsed < 0L) return fallback
            return parsed.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}
