package com.museswarm.app

/**
 * Internal Neural Bus & API-like Protocol Router for 1+30 MuseSwarm (v7).
 * Eliminates prompt self-matching, auto-resolves clarification cards, and validates real outputs.
 */
object SwarmBus {

    fun buildPlannerPrompt(userGoal: String, readyWorkerIds: List<String>, attachmentNames: List<String>): String {
        val workerList = readyWorkerIds.joinToString(", ")
        val filesLine = if (attachmentNames.isNotEmpty()) {
            "Attached files available to every worker: ${attachmentNames.joinToString(", ")}\n"
        } else ""

        return """
            [SWARM_ORCHESTRATOR_REQUEST]
            You are MAIN_30B, the master planner for ${readyWorkerIds.size} independent Muse accounts ($workerList).
            Split the user goal into ${readyWorkerIds.size} concrete, completely self-contained sub-tasks so each worker can finish its part without asking questions or waiting on anyone else.
            ${filesLine}Strict Output Format:
            For each worker ID in ($workerList), output one block starting with @@@ID and ending with @@@END (replace ID with the actual worker ID).
            Do NOT write any placeholder text or example tags.
            Do NOT ask clarifying questions.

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
            // 1. Prefer @@@W01 ... @@@END (take the LAST match to ignore any earlier text)
            val atRegex = Regex("""@@@$id\b[:\s]*(.*?)\s*@@@END""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            val atMatch = atRegex.findAll(cleanReply).lastOrNull()?.groupValues?.getOrNull(1)?.trim()

            // 2. Fallback to [TASK W01] ... [/TASK] (take LAST match)
            val tagMatch = if (atMatch.isNullOrBlank()) {
                val tagRegex = Regex("""\[TASK\s+$id\]\s*(.*?)\s*\[/TASK\]""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                tagRegex.findAll(cleanReply).lastOrNull()?.groupValues?.getOrNull(1)?.trim()
            } else atMatch

            // 3. Fallback to line starting with W01: (take LAST match)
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
                "Execute independent part ${idx + 1} of ${workerIds.size} for: \"$userGoal\". " +
                    "Make your own best autonomous choices and deliver the complete content directly."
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
            Master Goal: $masterGoal
            Your Assigned Sub-Task (1 of $totalWorkers): $assignedSubTask

            Execution Rules:
            - Complete your assigned sub-task directly and thoroughly right now.
            - NEVER ask clarifying questions, NEVER present option cards, and NEVER ask for permission—choose the best option automatically and execute immediately.
            - Do NOT wait for other workers.
            - Put your full output, data, or file/download links directly in your reply.
            - End your completed reply with: [DONE_$workerId]
        """.trimIndent()
    }

    fun buildMasterSynthesisPayload(
        userGoal: String,
        workerOutputs: Map<String, String>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("[SWARM_BUS_FINAL_SYNTHESIS]")
        sb.appendLine("All ${workerOutputs.size} workers have completed their assigned sub-tasks and their verified outputs are attached below.")
        sb.appendLine("IMPORTANT: Do NOT wait for any workers, do NOT ask clarifying questions, and do NOT say outputs are missing.")
        sb.appendLine("Synthesize ALL verified worker outputs below into the complete final deliverable for the user goal: \"$userGoal\".")
        sb.appendLine()
        for ((id, text) in workerOutputs) {
            sb.appendLine("[WORKER_${id}_OUTPUT]")
            sb.appendLine(text.take(1800))
            sb.appendLine("[/WORKER_${id}_OUTPUT]")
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
