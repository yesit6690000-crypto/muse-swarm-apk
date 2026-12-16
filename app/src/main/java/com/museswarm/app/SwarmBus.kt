package com.museswarm.app

/**
 * Internal Neural Bus v9:
 * MAIN_30B = Principal Staff Software Architect (Lead of all 30 Senior SWEs)
 * W01..W30 = 30 Senior Software Engineers executing parallel, verified sub-tasks
 */
object SwarmBus {

    fun buildPlannerPrompt(userGoal: String, readyWorkerIds: List<String>, attachmentNames: List<String>): String {
        val workerList = readyWorkerIds.joinToString(", ")
        val filesLine = if (attachmentNames.isNotEmpty()) {
            "Attached files available to every Senior SWE: ${attachmentNames.joinToString(", ")}\n"
        } else ""

        return """
            [PRINCIPAL_ARCHITECT_ORCHESTRATION]
            Role: You are MAIN_30B, the Principal Staff Software Architect leading ${readyWorkerIds.size} Senior Software Engineers ($workerList).
            Split the user goal into ${readyWorkerIds.size} independent, parallel, production-grade sub-tasks—one per Senior Software Engineer.
            CRITICAL RULES:
            - NEVER assign one Senior SWE to wait for another Senior SWE's output.
            - Every Senior SWE must produce complete, standalone, verified work immediately.
            - ONLY you (MAIN_30B, Principal Architect) will review, QA, and assemble the final master deliverable.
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
                    "Deliver complete, verified, production-grade output directly."
            }
        }
        return result
    }

    fun buildWorkerEnvelope(
        workerId: String,
        workerRole: String,
        masterGoal: String,
        assignedSubTask: String,
        totalWorkers: Int
    ): String {
        return """
            [SWARM_BUS_DISPATCH :: $workerId ($workerRole)]
            Persona: You are a Senior Software Engineer ($workerId) reporting to MAIN_30B (Principal Staff Architect).
            Master Goal: $masterGoal
            Your Assigned Module (1 of $totalWorkers): $assignedSubTask

            Senior Engineering Execution Rules:
            - Execute with Senior Software Engineer rigor, accuracy, and completeness right now.
            - NEVER ask clarifying questions, NEVER present option cards, and NEVER wait for other engineers.
            - Verify your own output, and include full results, code, data, or file/download links directly in your reply.
            - End your completed reply with: [DONE_$workerId]
        """.trimIndent()
    }

    fun buildMasterSynthesisPayload(
        userGoal: String,
        workerOutputs: Map<String, String>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("[PRINCIPAL_ARCHITECT_FINAL_SYNTHESIS]")
        sb.appendLine("You are MAIN_30B (Principal Staff Software Architect). All ${workerOutputs.size} Senior Software Engineers have completed their modules below.")
        sb.appendLine("IMPORTANT: Do NOT wait for any engineers, do NOT ask clarifying questions, and do NOT say outputs are missing.")
        sb.appendLine("Perform final QA, deduplication, and master synthesis of ALL verified Senior SWE outputs below into the final deliverable for: \"$userGoal\".")
        sb.appendLine()
        for ((id, text) in workerOutputs) {
            sb.appendLine("[SENIOR_SWE_${id}_OUTPUT]")
            sb.appendLine(text.take(1800))
            sb.appendLine("[/SENIOR_SWE_${id}_OUTPUT]")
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
        if (t.length < 50) return false
        if (isClarificationQuestion(t)) return false
        return true
    }
}
