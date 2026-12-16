package com.museswarm.app

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

object SwarmBus {

    data class WorkerDeliverable(
        val workerId: String,
        val fileName: String,
        val rawContent: String,
        val wordCount: Int,
        val checksum: String
    )

    fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }.take(12)
    }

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
            val escaped = Regex.escape(id)
            val regex = Regex("@@@$escaped\\s*([\\s\\S]*?)@@@END")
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
        2. Output the FULL raw text content inside the exact markers below so Principal Architect (MAIN_30B) can audit every line:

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
        val escaped = Regex.escape(workerId)
        val markerRegex = Regex("<<<FILE_START:$escaped>>>([\\s\\S]*?)<<<FILE_END:$escaped>>>")
        val extractedFromMarker = markerRegex.find(domDelta)?.groupValues?.get(1)?.trim()

        val bestContent = when {
            !extractedFromMarker.isNullOrBlank() -> extractedFromMarker
            !fetchedFileText.isNullOrBlank() && fetchedFileText.length > 100 -> fetchedFileText.trim()
            else -> domDelta
                .substringAfter("End your reply with: [DONE_$workerId]", domDelta)
                .replace("[DONE_$workerId]", "")
                .trim()
        }

        val words = bestContent.split(Regex("\\s+")).count { it.isNotBlank() }
        return WorkerDeliverable(
            workerId = workerId,
            fileName = "${workerId}_audited_payload.md",
            rawContent = bestContent,
            wordCount = words,
            checksum = sha256(bestContent)
        )
    }

    fun buildManifestJson(runId: String, masterGoal: String, deliverables: List<WorkerDeliverable>): String {
        val root = JSONObject()
        root.put("runId", runId)
        root.put("masterGoal", masterGoal)
        root.put("timestamp", System.currentTimeMillis())
        val arr = JSONArray()
        deliverables.forEach { d ->
            arr.put(JSONObject().apply {
                put("workerId", d.workerId)
                put("fileName", d.fileName)
                put("wordCount", d.wordCount)
                put("sha256", d.checksum)
            })
        }
        root.put("deliverables", arr)
        return root.toString(2)
    }

    fun buildPrincipalAuditPrompt(
        runId: String,
        masterGoal: String,
        deliverables: List<WorkerDeliverable>
    ): String {
        val manifest = deliverables.joinToString("\n") {
            "- ${it.workerId} | File: ${it.fileName} | Words: ${it.wordCount} | SHA256: ${it.checksum}"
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
            1. AUDIT EVERY FILE: Inspect every [AUDIT_TARGET] block below and attached files. Verify accuracy, deduplicate, and fix gaps.
            2. AUDIT REPORT TABLE: First output a Markdown audit table showing Worker ID, Word Count, Quality Score (1-10), and Audit Fixes applied.
            3. UNIFIED FINAL DELIVERABLE: Merge all audited worker contents into the final deliverable.
            4. Do NOT spawn your own internal sub-agents—use the audited worker payloads attached and embedded below.

            $bundledPayloads
        """.trimIndent()
    }
}
