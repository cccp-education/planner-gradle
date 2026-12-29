package planning

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property

public abstract class PlannerExtension {
    public abstract val aiProvider: Property<String>
    public abstract val intention: Property<String>
    public abstract val specsDir: DirectoryProperty

    /** PLN-REVIEW-1 — output directory for plan.json/metadata.json/plan.adoc. */
    public abstract val planOutputDir: DirectoryProperty
}
