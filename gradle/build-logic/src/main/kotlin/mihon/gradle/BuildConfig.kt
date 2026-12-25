package mihon.gradle

import org.gradle.api.Project

interface BuildConfig {
    val includeTelemetry: Boolean
    val uploadCrashlyticsMapping: Boolean
    val enableUpdater: Boolean
    val includeDependencyInfo: Boolean
}

val Project.Config: BuildConfig get() = object : BuildConfig {
    // Hard-disabled so TachiMeowmi never contacts Mihon's Firebase telemetry or GitHub release updater.
    override val includeTelemetry: Boolean = false

    override val uploadCrashlyticsMapping: Boolean = false

    override val enableUpdater: Boolean = false

    override val includeDependencyInfo: Boolean = project.flag("include-dependency-info") ?: false
}

private fun Project.flag(name: String): Boolean? = providers.gradleProperty(name).orNull
    ?.let { it.isEmpty() || it.toBoolean() }
