
import build.workspace.WorkspaceCatalogCoordinates

plugins {
    alias(libs.plugins.publish)
    id("education.cccp.build.gradle-plugin")
    id("education.cccp.build.publishing")
    id("education.cccp.build.cucumber")
    id("education.cccp.build.lint")
    // GBL-019 US-6 — deliverable smoke (executable plan.json, @Tag("smoke"), never in check).
    id("education.cccp.build.smoke")
    // CNV-21-4 — frozen quality policy (warnings-as-errors, explicit API, ABI, locking).
    id("education.cccp.build.quality")
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0"
    // CNV-HYG-3 — engineering hygiene convention resolved from the conventions
    // source tree (see `settings.gradle.kts` source substitution).
    id("education.cccp.build.hygiene")
}

// CNV-HYG-3 — the plugin is built either autonomously (root = planner-plugin)
// or from the repository root (`include(":planner-plugin")`); the `.github/`
// tree and `CHANGELOG.md` live at the repository root.
val repositoryRoot: File =
    if (rootProject.projectDir.name == "planner-plugin") {
        rootProject.projectDir.parentFile
    } else {
        rootProject.projectDir
    }
hygieneConventions {
    actionsPinned {
        enabled = true
        rootDir = repositoryRoot
    }
    changelog {
        enabled = true
        file = repositoryRoot.resolve("CHANGELOG.md").absolutePath
    }
    evals {
        enabled = true
    }
}

group = "education.cccp"
version =
    libs.plugins.planner
        .get()
        .version

// PINS-BOM-5 — channel-aware workspace-bom platform derived from the `ws` catalogue.
val workspaceBomPlatform: String =
    WorkspaceCatalogCoordinates.workspaceBomNotation(
        providers.gradleProperty("channel").getOrElse("central"),
        ws.versions.workspace.bom
            .get(),
    )

dependencies {
    compileOnly(platform(workspaceBomPlatform))
    testImplementation(platform(workspaceBomPlatform))

    implementation(kotlin("stdlib-jdk8"))
    implementation(gradleApi())
    implementation(gradleKotlinDsl())
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.langchain4j.core)
    implementation(libs.langchain4j.ollama)
    implementation(libs.jackson.databind)
    implementation(libs.jackson.kotlin)
    implementation(libs.koog.agents)
    implementation(libs.bundles.arrow)

    // N0 codebase contracts — source unique de vérité (ContextChannel, ChannelBudget, CompositeContext, CompositeContextConfig)
    implementation(ws.codebase.contracts)

    // N0 agent contracts — source unique de vérité (Plan, Epic, UserStory, GradleTask, TaskType, AgentState)
    implementation(ws.agent.contracts)

    // N1 codebase — LLM socle (EPIC PLN-LLM-HUB): LlmBuildService + LlmProvider
    implementation(ws.codebase.plugin)

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.named("pluginUnderTestMetadata").configure {
    dependsOn("jar")
}

tasks.named("validatePlugins").configure {
    dependsOn("jar")
}

// Exclude @Tag("integration") tests from the normal `test` task — they
// require a real Ollama instance (ConnectException on localhost:1 in CI).
// Run on demand via `./gradlew :planner-plugin:integrationTest`.
tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("integration")
    }
}

// Dedicated integration test task — runs JUnit tests tagged @Tag("integration")
// (e.g. DecomposeIntentionMultiCanalTest / DecomposeIntentionPluginTest GradleRunner
// scenarios requiring a real Ollama instance). Excluded from `check`; run on demand
// via `./gradlew :planner-plugin:integrationTest`. The cucumber engine is excluded
// so the CucumberTestRunner suite is not picked up.
val integrationTest =
    tasks.register<Test>("integrationTest") {
        group = "verification"
        description = "Runs integration tests (requires real Ollama)."
        testClassesDirs =
            sourceSets.test
                .get()
                .output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        shouldRunAfter(tasks.test)
        useJUnitPlatform {
            includeTags("integration")
            excludeEngines("cucumber")
        }
        filter {
            excludeTestsMatching("planning.steps.CucumberTestRunner")
        }
        jvmArgs("-XX:+EnableDynamicAgentLoading")
    }

gradlePlugin {
    website.set("https://github.com/cccp-education/planner-gradle/")
    vcsUrl.set("https://github.com/cccp-education/planner-gradle.git")

    plugins {
        create("planner") {
            id =
                libs.plugins.planner
                    .get()
                    .pluginId
            implementationClass = "planning.PlanningPlugin"
            displayName = "Planner Plugin"
            description =
                """
                Planning Expert — decomposes a high-level intention (natural language)
                into a structured execution plan (EPICs → User Stories → Gradle tasks)
                via LLM (LangChain4j). Outputs structured stdout.
                """.trimIndent()
            tags.set(listOf("planning", "llm", "langchain4j", "agile", "backlog"))
        }
    }
}

// GBL-019 US-6 — the deliverable smoke drives the production planning domain
// in-process (IntentionPlanner, PlanPersistence, StdoutFormatter), so the
// functional test classpath needs the plugin's own classes (same seam the
// document, capsule and codex pilots use).
configurations.named("functionalTestImplementation") {
    dependencies.add(project.dependencies.create(project.files(sourceSets.main.get().output)))
}

// GBL-019 US-6 — the deliverable is a *usable, executable* plan.json, proven by
// the @Tag("smoke") PlannerSmokeTest. Declaring the deliverable enables
// verifySmokeCoverage (wired to check): the declaration can never outlive its
// proof.
smoke {
    deliverable = "plan"
}

// GBL-019 US-6 — `functionalTest` currently carries only the @Tag("smoke") test,
// which the smoke convention excludes from `functionalTest`; keep the filtered
// empty run from failing `check` on Gradle's no-discovered-tests rule.
tasks.withType<Test>().matching { it.name == "functionalTest" }.configureEach {
    failOnNoDiscoveredTests = false
}

publishingConventions {
    publicationType = "PLUGIN"
    pomName = "Planner Gradle Plugin"
    pomDescription = gradlePlugin.plugins.getByName("planner").description
}
