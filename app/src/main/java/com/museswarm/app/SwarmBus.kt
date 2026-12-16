package com.museswarm.app

/**
 * Internal Neural Bus & API-like Protocol Router for 1+30 MuseSwarm.
 * Coordinates structured handoffs between MAIN_30B and W01..W30 without external paid APIs.
 */
object SwarmBus {

    fun buildPlannerPrompt(userGoal: String, readyWorkerIds: List<String>, attachmentNames: List<String>): String {
        val workerList = readyWorkerIds.joinToString(", ")
        val filesLine = if (attachmentNames.isNotEmpty()) {
            "Attached files available to every worker: ${attachmentNames.joinToString(", ")}\n"
        } else ""

        return """
            [SWARM_ORCHESTRATOR_REQUEST]
            You are MAIN_30B, the master planner of a ${readyWorkerIds.size}-worker team ($workerList).
            Break down the user goal into ${readyWorkerIds.size} independent, concrete, non-overlapping sub-tasks.
            ${filesLine}Rules:
            1. Output one line per worker using the exact tag format:
               [TASK W01] concrete action for W01 [/TASK]
            2. Replace W01 with each worker ID from: $workerList.
            3. Every task must be self-contained so the worker can complete it immediately on its own.
            4. Do NOT output placeholders or angle-bracket templates.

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
            // 1. Try strict [TASK W01] ... [/TASK] tag
            val tagRegex = Regex("""\[TASK\s+$id\]\s*(.*?)\s*\[/TASK\]""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            val tagMatch = tagRegex.find(cleanReply)?.groupValues?.getOrNull(1)?.trim()

            // 2. Fallback to line starting with W01: or [TASK W01]
            val lineMatch = if (tagMatch.isNullOrBlank()) {
                cleanReply.lines()
                    .map { it.trim() }
                    .firstOrNull { line ->
                        line.startsWith("$id:", ignoreCase = true) ||
                            line.startsWith("[$id]", ignoreCase = true) ||
                            line.startsWith("[TASK $id]", ignoreCase = true)
                    }
                    ?.substringAfter(":", "")
                    ?.ifBlank { null }
                    ?.trim()
            } else tagMatch

            val candidate = lineMatch?.trim().orEmpty()
            val isPlaceholder = candidate.contains("<instruction>", ignoreCase = true) ||
                candidate.contains("<specific", ignoreCase = true) ||
                candidate.startsWith("<") && candidate.endsWith(">") ||
                candidate.length < 18

            result[id] = if (!isPlaceholder) {
                candidate
            } else {
                "Execute independent part ${idx + 1} of ${workerIds.size} for the master goal: \"$userGoal\". " +
                    "Produce your complete, verified findings and content directly in your response."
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
            - Do NOT wait for other workers or ask what to do.
            - Put your full output, data, or file/download links in your reply.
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
        sb.appendLine("IMPORTANT: Do NOT wait for any workers, do NOT ask workers to finish, and do NOT say outputs are missing.")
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

    fun isValidWorkerOutput(text: String): Boolean {
        val t = text.trim()
        if (t.length < 40) return false
        val lower = t.lowercase()
        if (lower.contains("instruction came through empty")) return false
        if (lower.contains("what would you like me to do")) return false
        return true
    }
}
