package com.museswarm.app

/**
 * Internal Neural Bus v13:
 * - Embeds a unique RunID nonce ([RUN_ID:MSxxxxx]) per dispatch so old chat history can NEVER leak into a new run.
 * - Rejects "Still sending", "Idle", prompt-echoes, and clarification cards from being marked DONE.
 * - Attaches real downloaded/blob-captured/materialized files from W01..W30 directly to MAIN_30B.
 */
object SwarmBus {

    fun buildPlannerPrompt(userGoal: String, readyWorkerIds: List<String>, attachmentNames: List<String>, runId: String): String {
        val workerList = readyWorkerIds.joinToString(", ")
        val filesLine = if (attachmentNames.isNotEmpty()) {
            "Attached files available to every Senior SWE: ${attachmentNames.joinToString(", ")}\n"
        } else ""

        return """
            [PRINCIPAL_ARCHITECT_ORCHESTRATION :: RUN_ID:$runId]
            Role: You are MAIN_30B, the Principal Staff Software Architect leading ${readyWorkerIds.size} external Senior Software Engineers ($workerList).
            CRITICAL:
            - DO NOT execute this task yourself and DO NOT spawn your own internal subagents.
            - ONLY split the user goal into ${readyWorkerIds.size} independent, parallel sub-tasks—one per external Senior SWE ($workerList).
            - NEVER assign one worker to wait for another worker's output.
            - ONLY you (MAIN_30B) will assemble the final deliverable once their real files are attached back to you.
            ${filesLine}Strict Output Format:
            For each worker ID in ($workerList), output one block starting with @@@ID and ending with @@@END (replace ID with the actual worker ID).
            Do NOT write any placeholder text or example tags.

            User Goal: $userGoal
        """.trimIndent()
    }

    fun parseStrictPlan(
        assistantReply: String,
        workerIds: List<String>,
        userGoal: String
    ): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val cleanReply = assistantReply.trim()

        for ((idx, id) in workerIds.withIndex()) {
            val atRegex = Regex("""@@@$id\b[:\s]*(.*?)\s*@@@END""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            val atMatch = atRegex.findAll(cleanReply).lastOrNull()?.groupValues?.getOrNull(1)?.trim()

            val tagMatch = if (atMatch.isNullOrBlank()) {
                val tagRegex = Regex("""\[TASK\s+$id\]\s*(.*?)\s*\[/TASK\]""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                tagRegex.findAll(cleanReply).lastOrNull()?.groupValues?.getOrNull(1)?.trim()
            } else atMatch

            val lineMatch = if (tagMatch.isNullOrBlank()) {
                cleanReply.lines()
                    .map { it.trim() }
                    .lastOrNull { line ->
                        line.startsWith("$id:", ignoreCase = true) ||
                            line.startsWith("[$id]", ignoreCase = true)
                    }
                    ?.substringAfter(":", "")
                    ?.ifBlank { null }
                    ?.trim()
            } else tagMatch

            val candidate = lineMatch?.trim().orEmpty()
            val lower = candidate.lowercase()
            val isBad = candidate.length < 18 ||
                lower.contains("<instruction>") ||
                lower.contains("<specific") ||
                lower.contains("concrete action for") ||
                lower.contains("replace id with") ||
                (candidate.startsWith("<") && candidate.endsWith(">"))

            result[id] = if (!isBad) {
                candidate
            } else {
                "As Senior Software Engineer $id, execute independent parallel module ${idx + 1} of ${workerIds.size} for: \"$userGoal\". " +
                    "Deliver complete, verified, production-grade content or downloadable file directly."
            }
        }
        return result
    }

    fun buildWorkerEnvelope(
        workerId: String,
        workerRole: String,
        masterGoal: String,
        assignedSubTask: String,
        totalWorkers: Int,
        runId: String
    ): String {
        return """
            [SWARM_BUS_DISPATCH :: $workerId ($workerRole) :: RUN_ID:$runId]
            Persona: You are a Senior Software Engineer ($workerId) reporting to MAIN_30B (Principal Staff Architect).
            Master Goal: $masterGoal
            Your Assigned Module (1 of $totalWorkers): $assignedSubTask

            Senior Engineering Execution Rules:
            - Execute with Senior Software Engineer rigor, accuracy, and completeness right now.
            - NEVER ask clarifying questions, NEVER present option cards, and NEVER wait for other engineers.
            - Provide your full content/data/code directly in your response (and attach a downloadable file if applicable).
            - End your completed reply with: [DONE_${workerId}_$runId]
        """.trimIndent()
    }

    fun buildMasterSynthesisPayload(
        userGoal: String,
        workerOutputs: Map<String, String>,
        attachedFileNames: List<String>,
        runId: String
    ): String {
        val sb = StringBuilder()
        sb.appendLine("[PRINCIPAL_ARCHITECT_FINAL_SYNTHESIS :: RUN_ID:$runId]")
        sb.appendLine("You are MAIN_30B (Principal Staff Software Architect).")
        sb.appendLine("REAL FILES FROM ${workerOutputs.size} EXTERNAL WORKERS ARE ATTACHED DIRECTLY TO THIS MESSAGE: ${attachedFileNames.joinToString(", ")}")
        sb.appendLine("CRITICAL RULES:")
        sb.appendLine("- DO NOT spawn your own internal subagents to redo their work.")
        sb.appendLine("- Use the attached worker files directly in your workspace right now.")
        sb.appendLine("- Synthesize and assemble ALL attached worker files + outputs below into the final finished deliverable for: \"$userGoal\".")
        sb.appendLine()
        for ((id, text) in workerOutputs) {
            sb.appendLine("[SENIOR_SWE_${id}_SUMMARY]")
            sb.appendLine(text.take(1400))
            sb.appendLine("[/SENIOR_SWE_${id}_SUMMARY]")
            sb.appendLine()
        }
        return sb.toString()
    }

    fun isClarificationQuestion(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("which cut would you like") ||
            lower.contains("just need to know how you'd like") ||
            lower.contains("what would you like me to do") ||
            lower.contains("instruction came through empty") ||
            lower.contains("which option would you prefer") ||
            lower.contains("tell me specific subreddits") ||
            lower.contains("how would you like to proceed")
    }

    fun isValidWorkerOutput(text: String): Boolean {
        val t = text.trim()
        if (t.length < 40) return false
        val lower = t.lowercase()
        if (lower.contains("still sending")) return false
        if (lower == "message" || lower == "idle" || lower == "dispatched to muse cloud.") return false
        if (lower.startsWith("user goal:") || lower.startsWith("[swarm_bus_dispatch")) return false
        if (isClarificationQuestion(t)) return false
        return true
    }
}
