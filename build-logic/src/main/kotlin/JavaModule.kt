import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.jvm.toolchain.JavaCompiler
import org.gradle.language.base.plugins.LifecycleBasePlugin
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.module.ModuleFinder
import javax.inject.Inject

/**
 * Makes a module's JVM jar a named JPMS module, from the `module-info.java` at [descriptor], and registers
 * [CheckJavaModule] on the jar as `checkJavaModule`.
 *
 * kotlinc reads the descriptor and holds the Kotlin code to it, but only javac writes `module-info.class`, and it
 * refuses to export a package it sees no class of. So javac compiles the descriptor as if the Kotlin classes were
 * part of its own sources (`--patch-module`); the jar then picks the class up from javac's output.
 */
fun Project.configureJavaModule(
    descriptor: File,
    kotlinCompile: String,
    javaCompile: String,
    jar: String,
    runtimeClasspath: String,
): TaskProvider<CheckJavaModule> {
    if (!descriptor.isFile) throw GradleException("$path has no module descriptor at $descriptor")
    val name = moduleName(descriptor)
    val kotlinClasses = tasks.named(kotlinCompile, KotlinJvmCompile::class.java).flatMap { it.destinationDirectory }
    val compileJava = tasks.named(javaCompile, JavaCompile::class.java)
    compileJava.configure { options.compilerArgumentProviders.add(PatchModule(name, kotlinClasses)) }
    return tasks.register("checkJavaModule", CheckJavaModule::class.java) {
        description = "Checks that the JVM jar is the named module $name and that jlink links it."
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        moduleName.set(name)
        this.jar.set(tasks.named(jar, Jar::class.java).flatMap { it.archiveFile })
        modulePath.from(configurations.named(runtimeClasspath))
        javaCompiler.set(compileJava.flatMap { it.javaCompiler })
        report.set(layout.buildDirectory.file("reports/java-module.txt"))
    }
}

/** The name `module-info.java` declares, outside its comments. */
private fun moduleName(descriptor: File): String {
    val code = descriptor.readText()
        .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("""//.*"""), "")
    return Regex("""\bmodule\s+([\w.]+)\s*\{""").find(code)?.groupValues?.get(1)
        ?: throw GradleException("$descriptor declares no module")
}

/** `--patch-module` for javac: the module [moduleName] holds the classes in [classes] as well as its own sources. */
class PatchModule(
    @get:Input val moduleName: String,
    // An input of the compile task already: KGP puts the Kotlin classes on javac's classpath.
    @get:Internal val classes: Provider<Directory>,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> = listOf("--patch-module", "$moduleName=${classes.get().asFile.absolutePath}")
}

/**
 * Fails unless [jar] is the named module [moduleName], not an automatic one; exports every package it holds, as each
 * holds public API; and links into a runtime image with `jlink`, from the JDK that compiled it, with the modules of
 * [modulePath] it requires. That last step is the point of the descriptor: `jlink` refuses an automatic module, so a
 * modular program on an automatic library can't be linked as modules, with a launcher of its own.
 */
abstract class CheckJavaModule : DefaultTask() {
    @get:Input
    abstract val moduleName: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val jar: RegularFileProperty

    @get:Classpath
    abstract val modulePath: ConfigurableFileCollection

    @get:Nested
    abstract val javaCompiler: Property<JavaCompiler>

    /** The modules of the image; lets Gradle skip the task while its inputs are unchanged. */
    @get:OutputFile
    abstract val report: RegularFileProperty

    @get:Inject
    protected abstract val exec: ExecOperations

    @TaskAction
    fun check() {
        val name = moduleName.get()
        val jarFile = jar.get().asFile
        val descriptor = ModuleFinder.of(jarFile.toPath()).findAll().single().descriptor()
        val problems = buildList {
            if (descriptor.name() != name) add("the jar is the module ${descriptor.name()}, not $name")
            if (descriptor.isAutomatic) add("the jar is an automatic module: it has no module-info.class")
            val hidden = descriptor.packages() - descriptor.exports().filterNot { it.isQualified }.map { it.source() }.toSet()
            if (hidden.isNotEmpty()) add("the module doesn't export ${hidden.sorted().joinToString()}")
        }
        if (problems.isNotEmpty()) throw GradleException("$jarFile:\n" + problems.joinToString("\n"))

        val jdk = javaCompiler.get().metadata.installationPath.asFile
        val jmods = jdk.resolve("jmods").takeIf { it.isDirectory }
        val path = (listOf(jarFile) + modulePath.files + listOfNotNull(jmods)).joinToString(File.pathSeparator)
        val image = temporaryDir.resolve("image")
        image.deleteRecursively()
        try {
            run(tool(jdk, "jlink"), "--module-path", path, "--add-modules", name, "--output", image.path)
            val modules = run(tool(image, "java"), "--list-modules")
            if (modules.lines().none { it.substringBefore('@') == name }) {
                throw GradleException("jlink made an image without $name:\n$modules")
            }
            report.get().asFile.writeText(modules)
        } finally {
            image.deleteRecursively()
        }
    }

    private fun tool(home: File, name: String): String =
        home.resolve("bin").resolve(if (File.separatorChar == '\\') "$name.exe" else name).path

    /** Runs [command] and returns its output, failing with it when the command fails. */
    private fun run(vararg command: String): String {
        val output = ByteArrayOutputStream()
        val result = exec.exec {
            commandLine(*command)
            standardOutput = output
            errorOutput = output
            isIgnoreExitValue = true
        }
        val text = output.toString(Charsets.UTF_8)
        if (result.exitValue != 0) throw GradleException("${command.joinToString(" ")} failed:\n$text")
        return text
    }
}
