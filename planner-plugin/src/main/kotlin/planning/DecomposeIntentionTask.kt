package planning

import codebase.koog.llm.service.LlmBuildService
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.services.ServiceReference
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import planning.budget.BudgetWiring
import planning.lifecycle.LifecycleAdapter
import planning.llm.PlanningLlmService.aiProvider
import planning.llm.PlanningLlmService.resolveModel

/**
 * EPIC 3 — Multi-Canal Convergent : task câblée pour recevoir les 4 canaux de contexte
 * (EAGER, RAG, Graphify, Docs) en plus du SpecReader classique.
 * Compatible ascendante : si les canaux sont absents, fallback sur IntentionPlanner 4-param.
 *
 * EPIC PLN-LLM-HUB — le ChatModel est résolu via [LlmBuildService] (codebase N1
 * hub) injecté par Gradle DI, au lieu du legacy [OllamaBridge] standalone.
 */
@DisableCachingByDefault(because = "LLM output is probabilistic — never cache")
public abstract class DecomposeIntentionTask : DefaultTask() {
    @get:Input
    public abstract val intention: Property<String>

    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    @get:InputDirectory
    public abstract val specsDir: DirectoryProperty

    /**
     * PLN-REVIEW-1 — persisted plan directory (`plan.json` + `metadata.json` +
     * `plan.adoc`). The stdout contract remains the primary output.
     */
    @get:OutputDirectory
    public abstract val planOutputDir: DirectoryProperty

    @get:Input
    public abstract val aiProvider: Property<String>

    @get:ServiceReference
    public abstract val llmService: Property<LlmBuildService>

    // ── EPIC 3 : canaux multi-canal (optionnels pour compatibilité ascendante) ──

    @get:Optional
    @get:Input
    public abstract val eagerContext: Property<String>

    @get:Optional
    @get:Input
    public abstract val ragContext: Property<String>

    @get:Optional
    @get:Input
    public abstract val graphifyContext: Property<String>

    @get:Optional
    @get:Input
    public abstract val docsContext: Property<String>

    @TaskAction
    public fun decompose() {
        val intent = intention.get()
        val specContents =
            if (specsDir.isPresent) {
                SpecReader.read(specsDir.get().asFile.toPath())
            } else {
                emptyList()
            }
        val context = PlanningContext(intention = intent)

        val eagerCtx = eagerContext.orNull ?: ""
        val ragCtx = ragContext.orNull ?: ""
        val graphifyCtx = graphifyContext.orNull ?: ""
        val docsCtx = docsContext.orNull ?: ""

        val hasMultiChannel =
            eagerCtx.isNotBlank() ||
                ragCtx.isNotBlank() ||
                graphifyCtx.isNotBlank() ||
                docsCtx.isNotBlank()

        val budgeted =
            BudgetWiring.resolveBudgetedContexts(
                intention = intent,
                eagerCtx = eagerCtx,
                ragCtx = ragCtx,
                graphifyCtx = graphifyCtx,
                docsCtx = docsCtx,
                log = { msg -> logger.lifecycle(msg) },
            )

        val provider = aiProvider.get()
        val serviceProvider: Provider<LlmBuildService> = llmService
        val model = project.resolveModel(provider, serviceProvider)

        val plan =
            if (hasMultiChannel) {
                IntentionPlanner.plan(
                    intention = intent,
                    context = context,
                    specContents = specContents,
                    eagerContext = budgeted.eager,
                    ragContext = budgeted.rag,
                    graphifyContext = budgeted.graphify,
                    docsContext = budgeted.docs,
                    model = model,
                    logger = logger,
                )
            } else {
                IntentionPlanner.plan(
                    intention = intent,
                    context = context,
                    specContents = specContents,
                    model = model,
                    logger = logger,
                )
            }

        // EPIC PLN-LIFECYCLE US-2 — opt-in lifecycle-aware path.
        // When -Pagent.lifecycle=true, wrap the Plan into an AgentState.Planned (N0)
        // via LifecycleAdapter and emit the agent lifecycle header. Backward compat:
        // default false preserves the legacy stdout contract.
        val lifecycleEnabled =
            project.providers
                .gradleProperty("agent.lifecycle")
                .orElse("false")
                .get() == "true"
        if (lifecycleEnabled) {
            val contextReady =
                LifecycleAdapter.toContextReady(
                    context = context,
                    eagerContext = budgeted.eager,
                    ragContext = budgeted.rag,
                    graphifyContext = budgeted.graphify,
                    docsContext = budgeted.docs,
                )
            if (contextReady != null) {
                val planned =
                    LifecycleAdapter.toPlanned(
                        plan = plan,
                        intention = intent,
                        compositeContext = contextReady.compositeContext,
                        afnorCorpus = contextReady.afnorCorpus,
                    )
                if (planned != null) {
                    println("[LIFECYCLE] phase=${planned.phase} intention=${planned.intention}")
                }
            }
        }

        val output = StdoutFormatter.format(plan)
        println(output)

        // PLN-REVIEW-1 — persist the plan + pivot metadata (additive; stdout
        // remains the primary contract). The plan never re-invokes the LLM.
        val planDir = planOutputDir.get().asFile
        val metadataModel = project.findProperty("ollama.modelName")?.toString() ?: provider
        val planFile =
            PlanPersistence.write(
                plan = plan,
                outputDir = planDir,
                model = metadataModel,
                version = project.version.toString(),
                asciiDoc = output,
            )
        logger.lifecycle("[plan] {}", planFile.absolutePath)
    }
}
