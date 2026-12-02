package id.vern.antigravity.viewmodel

data class TurnEvaluationInput(
    val currentTurn: Int,
    val exitCode: Int,
    val authRequired: Boolean,
    val hasActiveSession: Boolean,
    val turnText: String,
    val turnExecutedToolCount: Int,
    val stopReason: String?
)

data class TurnContinuationDecision(
    val shouldContinue: Boolean,
    val reason: String
)

object TurnContinuationPolicy {
    const val MAX_AUTO_CONTINUATIONS = 5
    const val MAX_TOTAL_TURNS = 1 + MAX_AUTO_CONTINUATIONS
    const val CONTINUATION_PROMPT =
        "Continue executing all remaining steps of the user's request until completely finished, without stopping after intermediate steps. Provide the complete final answer once done."

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val INCOMPLETE_MARKERS = listOf(
        "initial step completed",
        "awaiting further instructions",
        "waiting for further instructions",
        "pemeriksaan langkah awal selesai",
        "silakan berikan instruksi lanjutan",
        "menunggu instruksi lanjutan",
        "inspection completed. awaiting",
        "pemeriksaan selesai. silakan berikan"
    )

    fun isIncompleteStepText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 500) return false
        val normalized = WHITESPACE_REGEX.replace(trimmed.lowercase(), " ")
        return INCOMPLETE_MARKERS.any { normalized.contains(it) }
    }

    fun evaluate(input: TurnEvaluationInput): TurnContinuationDecision {
        if (input.exitCode != 0) {
            return TurnContinuationDecision(false, "non_zero_exit(${input.exitCode})")
        }
        if (input.authRequired) {
            return TurnContinuationDecision(false, "auth_required")
        }
        if (!input.hasActiveSession) {
            return TurnContinuationDecision(false, "no_active_session")
        }
        if (input.currentTurn >= MAX_TOTAL_TURNS) {
            return TurnContinuationDecision(false, "max_continuations_reached($MAX_AUTO_CONTINUATIONS)")
        }

        val normStop = input.stopReason?.trim()?.lowercase().orEmpty()
        if (normStop == "cancelled" || normStop == "refusal") {
            return TurnContinuationDecision(false, "stop_reason_$normStop")
        }
        if (normStop == "max_turn_requests") {
            return TurnContinuationDecision(true, "acp_max_turn_requests")
        }
        if (input.turnExecutedToolCount <= 0) {
            return TurnContinuationDecision(false, "no_tools_in_turn")
        }

        val trimmedText = input.turnText.trim()
        if (trimmedText.isEmpty()) {
            val reason = if (normStop == "max_tokens") "acp_max_tokens_empty_text" else "tools_without_text"
            return TurnContinuationDecision(true, reason)
        }
        if (isIncompleteStepText(trimmedText)) {
            return TurnContinuationDecision(true, "stalled_interim_text")
        }
        return TurnContinuationDecision(false, "has_final_response")
    }
}
