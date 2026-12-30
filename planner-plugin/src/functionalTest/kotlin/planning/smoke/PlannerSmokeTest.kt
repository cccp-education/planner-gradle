// SPDX-License-Identifier: Apache-2.0
package planning.smoke

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import contracts.agent.GradleTask
import contracts.agent.TaskType
import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.model.chat.ChatModel
import dev.langchain4j.model.chat.request.ChatRequest
import dev.langchain4j.model.chat.response.ChatResponse
import org.gradle.api.logging.Logging
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import planning.IntentionPlanner
import planning.PlanPersistence
import planning.PlanningContext
import planning.StdoutFormatter
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * GBL-019 US-6 — deliverable smoke of the planner pipeline (rollout).
 *
 * The smoke drives the **production** planning domain on a reduced, versioned
 * LLM fixture that carries two domain defects: the first answer is a truncated
 * JSON document (an LLM response cut mid-object), the second answer is valid
 * JSON whose first task omits `toolType`, `expectedOutput` and `maxRetries`.
 * The production retry loop must recover from the truncated answer and the
 * production defaults must repair the partial task.
 *
 * The artefact is `plan.json` — the very file `generatePlan` persists, written
 * through [PlanPersistence]. The smoke then reloads the persisted file and
 * asserts usage properties: valid schema, non-empty ordered tasks, repaired
 * defaults, preserved tool types — and **executes one of the plan's Gradle
 * tasks for real** in a throw-away consumer project through Gradle TestKit
 * (offline, no network, no LLM). This closes the known planner hole: a
 * `plan.json` that is produced but never executed.
 *
 * The verdict is recorded as TSV in the `smoke.checksFile` system property file;
 * `writeSmokeReport` derives the verdict and writes `build/smoke/report.json`.
 */
@Tag("smoke")
class PlannerSmokeTest {
    @field:TempDir
    lateinit var workDir: File

    @Test
    fun `dirty llm response becomes a valid plan whose task really executes`() {
        val started = System.currentTimeMillis()
        val checks = mutableListOf<Check>()
        var failure: Throwable? = null
        try {
            produceAndExecute(checks)
        } catch (e: Throwable) {
            // The checks file must exist even when the harness breaks: a report is
            // the whole point of the convention (GBL-019 D7).
            checks += Check(id = "smoke-harness", passed = false, detail = "${e.javaClass.simpleName}: ${e.message}")
            failure = e
        } finally {
            writeChecks(checks, System.currentTimeMillis() - started)
        }
        failure?.let { throw it }

        // Usage property — the persisted plan is usable: every check passed.
        assertEquals(emptyList(), checks.filterNot { it.passed }, "every smoke check must pass")
    }

    private fun produceAndExecute(checks: MutableList<Check>) {
        val malformed = fixture("smoke/plan-response-malformed.json").readText()
        val dirty = fixture("smoke/plan-response.json").readText()
        assertTrue(dirty.contains("\"gradleTask\": \"./gradlew smokeProbe\""), "the fixture must declare an executable Gradle task")

        val model = ScriptedChatModel(listOf(malformed, dirty))
        val intention = "Prove the deliverable plan is executable"
        val plan =
            IntentionPlanner.plan(
                intention = intention,
                context = PlanningContext(intention = intention),
                specContents = emptyList(),
                model = model,
                logger = Logging.getLogger("planning.smoke.PlannerSmokeTest"),
            )
        checks +=
            Check(
                id = "retry-recovered-dirty-llm",
                passed = model.invokeCount == 2,
                detail = "llm invocations=${model.invokeCount} (expected 2: one truncated response, one partial plan)",
            )

        val outputDir = workDir.resolve("planner")
        val stdout = StdoutFormatter.format(plan)
        val planFile = PlanPersistence.write(plan, outputDir, model = "fake-smoke-llm", version = "smoke", asciiDoc = stdout)
        val metadataFile = outputDir.resolve(PlanPersistence.METADATA_JSON)
        val asciiDocFile = outputDir.resolve(PlanPersistence.PLAN_ASCIIDOC)
        checks +=
            Check(
                id = "plan-files-written",
                passed = planFile.isFile && metadataFile.isFile && asciiDocFile.isFile,
                detail = "plan.json=${planFile.isFile} metadata.json=${metadataFile.isFile} plan.adoc=${asciiDocFile.isFile}",
            )

        val reloaded = PlanPersistence.read(planFile)
        val tree = jacksonObjectMapper().readTree(planFile)
        val metadata = jacksonObjectMapper().readTree(metadataFile)
        val schemaValid =
            reloaded == plan &&
                tree.has("title") &&
                tree.has("epics") &&
                tree["epics"].isArray &&
                tree["epics"].size() == 1 &&
                tree.has("totalPoints") &&
                tree.has("estimatedSessions") &&
                metadata["source"].asText() == "planner" &&
                metadata["type"].asText() == "Plan" &&
                asciiDocFile.readText() == stdout
        checks +=
            Check(
                id = "plan-schema-valid",
                passed = schemaValid,
                detail = "title=${tree["title"]?.asText()} epics=${tree["epics"]?.size()} points=${tree["totalPoints"]?.asInt()}",
            )

        val tasks = reloaded.epics.flatMap { epic -> epic.userStories.flatMap { userStory -> userStory.tasks } }
        val tasksNonEmpty =
            tasks.size == 3 &&
                tasks.all { task ->
                    task.description.isNotBlank() &&
                        when (task.toolType) {
                            TaskType.GRADLE -> task.gradleTask.isNotBlank()
                            TaskType.EDIT_FILE, TaskType.EXEC_SHELL -> task.target.isNotBlank()
                        }
                }
        checks +=
            Check(
                id = "plan-tasks-non-empty",
                passed = tasksNonEmpty,
                detail = "tasks=${tasks.size} descriptions=${tasks.map { it.description }}",
            )

        val probeTask = tasks.firstOrNull { it.description == "Run the smoke probe task" }
        val defaultsRepaired =
            probeTask != null &&
                probeTask.toolType == TaskType.GRADLE &&
                probeTask.gradleTask == "./gradlew smokeProbe" &&
                probeTask.expectedOutput == "BUILD SUCCESSFUL" &&
                probeTask.maxRetries == 3
        checks +=
            Check(
                id = "plan-defaults-repaired",
                passed = defaultsRepaired,
                detail =
                    "toolType=${probeTask?.toolType} expectedOutput=${probeTask?.expectedOutput} " +
                        "maxRetries=${probeTask?.maxRetries}",
            )

        val editTask = tasks.firstOrNull { it.description == "Write the plan marker file" }
        val shellTask = tasks.firstOrNull { it.description == "Inspect the probe result" }
        val toolsPreserved =
            editTask != null &&
                editTask.toolType == TaskType.EDIT_FILE &&
                editTask.target == "build/plan-marker.txt" &&
                shellTask != null &&
                shellTask.toolType == TaskType.EXEC_SHELL &&
                shellTask.target == "cat build/smoke-probe.txt" &&
                shellTask.expectedOutput == "SMOKE_PROBE_OK" &&
                shellTask.maxRetries == 1
        checks +=
            Check(
                id = "plan-tool-types-preserved",
                passed = toolsPreserved,
                detail = "EDIT_FILE=${editTask?.toolType}:${editTask?.target} EXEC_SHELL=${shellTask?.toolType}:${shellTask?.target}",
            )

        val markers = listOf("[PLAN]", "[EPIC]", "[US]", "[TASK]").map { stdout.indexOf(it) }
        val stdoutOrdered = markers.all { it >= 0 } && markers.zipWithNext().all { (left, right) -> left < right }
        val storyDescriptions =
            reloaded.epics
                .single()
                .userStories
                .map { it.description }
        val taskDescriptions = tasks.map { it.description }
        val orderPreserved =
            reloaded.title == "Deliverable smoke plan" &&
                reloaded.epics.map { it.name } == listOf("SMOKE-0") &&
                storyDescriptions == listOf("Run the generated plan probe", "Keep the shell tool contract") &&
                taskDescriptions == listOf("Run the smoke probe task", "Write the plan marker file", "Inspect the probe result") &&
                stdoutOrdered
        checks +=
            Check(
                id = "plan-order-preserved",
                passed = orderPreserved,
                detail = "epics=${reloaded.epics.size} tasks=${tasks.size} stdoutOrdered=$stdoutOrdered",
            )

        // Usage property — the persisted plan is *executable*: take the Gradle
        // invocation from the reloaded plan.json and run it for real.
        if (probeTask == null) {
            checks += Check(id = "plan-task-executed", passed = false, detail = "no executable GRADLE task in plan.json")
            return
        }
        executePlanTask(checks, probeTask)
    }

    private fun executePlanTask(
        checks: MutableList<Check>,
        task: GradleTask,
    ) {
        val tokens =
            task.gradleTask
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
        val arguments =
            when (tokens.firstOrNull()) {
                "./gradlew", "gradlew" -> tokens.drop(1)
                else -> tokens
            }
        assertTrue(arguments.isNotEmpty(), "the planned Gradle task '${task.gradleTask}' must carry a task name")

        val consumer = workDir.resolve("consumer").apply { mkdirs() }
        consumer.resolve("settings.gradle").writeText(
            """
            rootProject.name = "planner-smoke-consumer"
            """.trimIndent() + "\n",
        )
        consumer.resolve("build.gradle").writeText(
            """
            tasks.register("smokeProbe") {
                doLast {
                    def marker = file("build/smoke-probe.txt")
                    marker.parentFile.mkdirs()
                    marker.text = "SMOKE_PROBE_OK"
                    println("SMOKE_PROBE_OK")
                }
            }
            """.trimIndent() + "\n",
        )

        val outcome: TaskOutcome?
        val output: String
        try {
            val result =
                GradleRunner
                    .create()
                    .withProjectDir(consumer)
                    .withArguments(arguments + listOf("--offline", "--console=plain"))
                    .build()
            outcome = result.task(":${arguments.first()}")?.outcome
            output = result.output
        } catch (e: Exception) {
            checks +=
                Check(
                    id = "plan-task-executed",
                    passed = false,
                    detail = "gradle execution of '${task.gradleTask}' failed: ${e.javaClass.simpleName}: ${e.message}",
                )
            return
        }

        val marker = consumer.resolve("build/smoke-probe.txt")
        val expectedOutputPresent = output.contains(task.expectedOutput)
        val markerContent = if (marker.isFile) marker.readText().trim() else ""
        val executed =
            outcome == TaskOutcome.SUCCESS &&
                expectedOutputPresent &&
                output.contains("SMOKE_PROBE_OK") &&
                markerContent == "SMOKE_PROBE_OK"
        checks +=
            Check(
                id = "plan-task-executed",
                passed = executed,
                detail =
                    "task=${arguments.joinToString(" ")} outcome=$outcome expectedOutput='${task.expectedOutput}' " +
                        "present=$expectedOutputPresent marker='$markerContent'",
            )
    }

    private fun fixture(path: String): File {
        val resource = javaClass.classLoader.getResource(path) ?: fail("fixture not found on the classpath: $path")
        return File(resource.toURI())
    }

    private fun writeChecks(
        checks: List<Check>,
        durationMs: Long,
    ) {
        val target = System.getProperty("smoke.checksFile") ?: return
        val file = File(target)
        file.parentFile?.mkdirs()
        file.writeText(
            buildString {
                appendLine("artifact=plan")
                appendLine("durationMs=$durationMs")
                checks.forEach { check ->
                    appendLine("${if (check.passed) "PASS" else "FAIL"}\t${check.id}\t${check.detail}")
                }
            },
        )
    }

    /** Deterministic scripted fake LLM: returns the next fixture answer per call. */
    private class ScriptedChatModel(
        private val responses: List<String>,
    ) : ChatModel {
        var invokeCount: Int = 0
            private set

        override fun doChat(request: ChatRequest): ChatResponse {
            val response = responses.getOrElse(invokeCount) { responses.last() }
            invokeCount++
            return ChatResponse.builder().aiMessage(AiMessage.from(response)).build()
        }
    }

    private data class Check(
        val id: String,
        val passed: Boolean,
        val detail: String,
    )
}
