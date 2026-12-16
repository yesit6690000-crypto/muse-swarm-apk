package com.museswarm.app

object SwarmBus {

    data class WorkerDeliverable(
        val workerId: String,
        val fileName: String,
        val rawContent: String,
        val wordCount: Int,
        val checksum: String
    )

    fun buildPlannerPrompt(runId: String, userGoal: String, workerIds: List<String>): String {
        val idList = workerIds.joinToString(", ")
        return """
            [PRINCIPAL_ARCHITECT_TASK_SPLIT :: RUN_ID:$runId]
            You are MAIN_30B (Principal Staff Software Architect).
            Decompose the user goal into ${workerIds.size} independent, non-overlapping parallel sub-tasks—one for each Senior SWE: $idList.
            CRITICAL RULES:
            - Do NOT spawn your own internal sub-agents.
            - NEVER make one worker wait for another worker.
            - Output one block per worker ID using exact markers:
              @@@ID
              <concise, self-contained engineering & research instruction>
              @@@END
            User Goal: $userGoal
        """.trimIndent()
    }

    fun parseWorkerTasks(plannerOutput: String, workerIds: List<String>, fallbackGoal: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (id in workerIds) {
            val regex = Regex("@@@$id\\s*([\\s\\S]*?)@@@END")
            val match = regex.findAll(plannerOutput).lastOrNull()?.groupValues?.get(1)?.trim()
            result[id] = if (!match.isNullOrBlank() && match.length > 15) {
                match
            } else {
                "Execute your specialized part for: $fallbackGoal"
            }
        }
        return result
    }

    fun buildWorkerEnvelope(
        runId: String,
        workerId: String,
        roleTitle: String,
        masterGoal: String,
        subTask: String
    ): String = """
        [SWARM_BUS_DISPATCH :: $workerId ($roleTitle) :: RUN_ID:$runId]
        Master Goal: $masterGoal
        Assigned Sub-Task: $subTask

        STRICT EXECUTION & INTERCONNECT RULES:
        1. Complete your sub-task independently right now. Do NOT ask questions or wait for other workers.
        2. Generate your requested file(s) AND output the FULL raw text content inside the exact markers below so Principal Architect (MAIN_30B) can audit every line:

        <<<FILE_START:$workerId>>>
        [Write the complete, unabridged file content here — no placeholders, no truncation]
        <<<FILE_END:$workerId>>>

        3. End your reply with: [DONE_$workerId]
    """.trimIndent()

    fun isClarificationQuestion(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("which cut would you like") ||
            lower.contains("want me to quiz you") ||
            lower.contains("what would you like me to do") ||
            lower.contains("came through empty")
    }

    fun isValidWorkerOutput(workerId: String, text: String): Boolean {
        val cleaned = text.trim()
        if (cleaned.length < 60) return false
        if (cleaned.contains("Still sending") || cleaned.contains("is warming up")) return false
        if (isClarificationQuestion(cleaned)) return false
        return cleaned.contains("[DONE_$workerId]") ||
            cleaned.contains("<<<FILE_END:$workerId>>>") ||
            cleaned.length > 250
    }

    fun extractDeepContent(workerId: String, domDelta: String, fetchedFileText: String?): WorkerDeliverable {
        val markerRegex = Regex("<<<FILE_START:$workerId>>>([\\s\\S]*?)<<<FILE_END:$workerId>>>")
        val extractedFromMarker = markerRegex.find(domDelta)?.groupValues?.get(1)?.trim()

        val bestContent = when {
            !fetchedFileText.isNullOrBlank() && fetchedFileText.length > 100 -> fetchedFileText.trim()
            !extractedFromMarker.isNullOrBlank() -> extractedFromMarker
            else -> domDelta
                .substringAfter("End your reply with: [DONE_$workerId]", domDelta)
                .replace("[DONE_$workerId]", "")
                .trim()
        }

        val words = bestContent.split(Regex("\\s+")).count { it.isNotBlank() }
        val hash = bestContent.hashCode().toUInt().toString(16).padStart(8, '0')

        return WorkerDeliverable(
            workerId = workerId,
            fileName = "${workerId}_audited_payload.md",
            rawContent = bestContent,
            wordCount = words,
            checksum = hash
        )
    }

    fun buildPrincipalAuditPrompt(
        runId: String,
        masterGoal: String,
        deliverables: List<WorkerDeliverable>
    ): String {
        val manifest = deliverables.joinToString("\n") {
            "- ${it.workerId} | File: ${it.fileName} | Words: ${it.wordCount} | Checksum: ${it.checksum}"
        }

        val bundledPayloads = deliverables.joinToString("\n\n") { d ->
            """
            ==================================================
            [AUDIT_TARGET :: ${d.workerId} :: ${d.fileName} (${d.wordCount} words)]
            ==================================================
            ${d.rawContent}
            [/AUDIT_TARGET :: ${d.workerId}]
            """.trimIndent()
        }

        return """
            [PRINCIPAL_ARCHITECT_DEEP_AUDIT :: RUN_ID:$runId]
            You are MAIN_30B (Principal Staff Software Architect & Chief Auditor).
            Master Goal: $masterGoal

            INCOMING INTERCONNECTED WORKER FILES (${deliverables.size} verified payloads):
            $manifest

            MANDATORY AUDIT & ASSEMBLY PROTOCOL:
            1. AUDIT EVERY FILE: Inspect the full text inside every [AUDIT_TARGET] block below. Verify accuracy, completeness, and remove duplicates.
            2. AUDIT REPORT TABLE: First output a Markdown audit table showing Worker ID, Word Count, Quality Score (1-10), and Audit Fixes applied.
            3. UNIFIED FINAL DELIVERABLE: Merge all audited worker contents into the final deliverable (and generate the final downloadable file if requested).
            4. Do NOT spawn your own internal sub-agents—use the audited worker payloads attached and embedded below.

            $bundledPayloads
        """.trimIndent()
    }

    // Backwards-compatible wrapper so SwarmForegroundService always compiles cleanly
    fun buildFinalSynthesisPrompt(
        runId: String,
        masterGoal: String,
        workerOutputs: Map<String, String>,
        attachedFileNames: List<String> = emptyList()
    ): String {
        val deliverables = workerOutputs.map { (id, text) ->
            extractDeepContent(id, text, null)
        }
        return buildPrincipalAuditPrompt(runId, masterGoal, deliverables)
    }
}
