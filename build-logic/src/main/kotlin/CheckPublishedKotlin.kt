import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.publish.tasks.GenerateModuleMetadata
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SkipWhenEmpty
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.language.base.plugins.LifecycleBasePlugin
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

/**
 * The version of the Kotlin standard library and kotlin-test that the module asks its consumers for: the catalog's
 * `kotlinCoreLibraries`, which must be a release of [floor], the API version the module compiles against.
 *
 * The Kotlin Gradle plugin would otherwise make every published module depend on the standard library of the compiler
 * that built it, so a compiler upgrade alone would raise what consumers need.
 */
fun Project.kotlinCoreLibraries(floor: KotlinVersion): String {
    val version = catalogCoreLibraries()
    check(version.startsWith("${floor.version}.")) {
        "kotlinCoreLibraries $version in the version catalog isn't a release of Kotlin ${floor.version}, the API " +
            "version the modules compile against; the two move together."
    }
    return version
}

private fun Project.catalogCoreLibraries(): String =
    extensions.getByType(VersionCatalogsExtension::class.java).named("libs")
        .findVersion("kotlinCoreLibraries").get().requiredVersion

/**
 * Fails when a published module would ask its consumers for a Kotlin library, such as the standard library or
 * kotlin-test, in a version other than [floor]: the dependency in each variant of the Gradle module metadata, which
 * the POM is written from.
 */
@CacheableTask
abstract class CheckPublishedKotlin : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    @get:SkipWhenEmpty
    abstract val moduleFiles: ConfigurableFileCollection

    /** The version every Kotlin library dependency must ask for. */
    @get:Input
    abstract val floor: Property<String>

    /** Empty when the check passes; lets Gradle skip the task while its inputs are unchanged. */
    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val problems = moduleFiles.files.sorted().flatMap { file ->
            kotlinOffTheFloor(file.readText(), floor.get()).map { "${file.path}: $it" }
        }
        report.get().asFile.writeText(problems.joinToString("\n"))
        if (problems.isNotEmpty()) {
            throw GradleException(
                "Published modules would ask for Kotlin libraries other than ${floor.get()}, the catalog's " +
                    "kotlinCoreLibraries:\n" + problems.joinToString("\n"),
            )
        }
    }
}

/**
 * `variant: group:module:version` for each dependency on a Kotlin library, of any variant of the Gradle module
 * metadata [moduleJson], that doesn't require exactly [floor].
 */
internal fun kotlinOffTheFloor(moduleJson: String, floor: String): List<String> {
    val metadata = JsonSlurper().parseText(moduleJson) as Map<*, *>
    return (metadata["variants"] as List<*>).flatMap { variant ->
        variant as Map<*, *>
        (variant["dependencies"] as List<*>?).orEmpty().mapNotNull { dependency ->
            dependency as Map<*, *>
            val required = (dependency["version"] as Map<*, *>?)?.get("requires")
            if (dependency["group"] != "org.jetbrains.kotlin" || required == floor) return@mapNotNull null
            "${variant["name"]}: ${dependency["group"]}:${dependency["module"]}:${required ?: "(no version)"}"
        }
    }
}

/**
 * Registers [CheckPublishedKotlin] over the module metadata of every publication as `checkPublishedKotlin`, against the
 * catalog's `kotlinCoreLibraries` rather than whatever the build set, so that losing the setting fails the check.
 */
fun Project.registerCheckPublishedKotlin(): TaskProvider<CheckPublishedKotlin> =
    tasks.register("checkPublishedKotlin", CheckPublishedKotlin::class.java) {
        description = "Fails on published Kotlin library dependencies other than the catalog's kotlinCoreLibraries."
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        moduleFiles.from(project.tasks.withType(GenerateModuleMetadata::class.java))
        floor.set(project.catalogCoreLibraries())
        report.set(layout.buildDirectory.file("reports/published-kotlin.txt"))
    }
