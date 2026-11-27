/*
 * Copyright 2026 Andrei Volkau
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.github.wolfandrei.repodocs.tasks

import io.github.wolfandrei.repodocs.Bundled
import io.github.wolfandrei.repodocs.DiagramLayout
import io.github.wolfandrei.repodocs.markdown.MarkdownPage
import io.github.wolfandrei.repodocs.plantuml.GraphvizValueSource
import io.github.wolfandrei.repodocs.plantuml.IncludeCheck
import io.github.wolfandrei.repodocs.plantuml.PlantUmlError
import io.github.wolfandrei.repodocs.plantuml.PlantUmlReport
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

/**
 * Renders the PlantUML diagrams to SVG with the PlantUML jar in a separate JVM, one run per directory of diagrams.
 * For `<dir>/<name>.puml` (`<dir>` is relative to the repository root) the task writes
 * `<outputDirectory>/svg/<dir>/<name>.svg`, as the PlantUML command line names it.
 *
 * The layout engine is Graphviz `dot` if [layout] is [DiagramLayout.DOT], or [DiagramLayout.AUTO] and Graphviz is
 * found ([graphviz]), otherwise the built-in Smetana.
 *
 * A diagram with an error does not fail the task: PlantUML draws the error into the SVG, and the task writes it to
 * [reportFile], which `docsCheck` reads. So the site is built even with a broken diagram.
 */
@CacheableTask
internal abstract class RenderPlantUmlTask @Inject constructor(
    private val execOperations: ExecOperations
) : DefaultTask() {
    /** Diagrams to render, `.puml`. */
    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val diagrams: ConfigurableFileCollection

    @get:Internal
    abstract val pages: ConfigurableFileCollection

    /** Only the fences and their location affect rendering when a Markdown page changes. */
    @get:Input
    val diagramBlocks: Map<String, Map<Int, String>>
        get() = pages.relativeTo(repositoryRoot.get().asFile).mapValues { (path, page) ->
            MarkdownPage(path, page.readText()).diagramBlocks
        }.filterValues { it.isNotEmpty() }

    /** Files the diagrams include, such as `.iuml`. */
    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val includes: ConfigurableFileCollection

    @get:Internal
    abstract val repositoryRoot: DirectoryProperty

    /**
     * The Gradle user home, where the PlantUML jars of the plugin are unpacked; see [Bundled]. A new PlantUML comes
     * with a new plugin jar, which Gradle tracks as the implementation of the task.
     */
    private val gradleUserHome: java.io.File = project.gradle.gradleUserHomeDir

    private fun plantUmlClasspath() = Bundled.plantUmlClasspath(gradleUserHome)

    @get:Input
    abstract val layout: Property<DiagramLayout>

    /** Graphviz of the machine as `GraphvizValueSource` gives it: `<path>|<version>` or empty. */
    @get:Input
    abstract val graphviz: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    /** Paths of the diagrams relative to the repository root: they set the paths of the SVG files. */
    @get:Input
    val diagramPaths: List<String>
        get() = diagrams.relativeTo(repositoryRoot.get().asFile).keys.toList()

    @TaskAction
    fun render() {
        val root = repositoryRoot.get().asFile
        val blocks = diagramBlocks
        val outside = IncludeCheck(root).problems(diagrams.files.sortedBy { it.path }, blocks)
        if (outside.isNotEmpty()) {
            throw GradleException(
                "PlantUML is not run: a diagram may read only the repository and the PlantUML standard library\n" +
                    outside.joinToString("\n") { "  $it" }
            )
        }
        val output = outputDirectory.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        output.resolve(SVG_DIR).mkdirs()
        if (diagrams.isEmpty && blocks.isEmpty()) {
            PlantUmlReport(emptyList()).write(reportFile.get().asFile)
            return
        }
        val dot = GraphvizValueSource.path(graphviz.get())
        val engine = when (layout.get()) {
            DiagramLayout.SMETANA -> DiagramLayout.SMETANA
            DiagramLayout.DOT -> dot?.let { DiagramLayout.DOT }
                ?: throw GradleException(
                    "plantUml.layout is DOT, but Graphviz dot is not found: install Graphviz or set GRAPHVIZ_DOT"
                )
            DiagramLayout.AUTO -> if (dot != null) DiagramLayout.DOT else DiagramLayout.SMETANA
        }
        logger.info("PlantUML layout engine: ${engine.name.lowercase()}${dot?.let { " ($it)" }.orEmpty()}")

        val errors = diagrams.relativeTo(root).keys
            .groupBy { it.substringBeforeLast('/', "") }
            .flatMap { (directory, paths) ->
                renderDirectory(directory, paths, output.resolve("$SVG_DIR/$directory").path, engine, dot)
            } + blocks.flatMap { (page, fences) ->
                fences.mapNotNull { (line, source) ->
                    val svg = output.resolve("$INLINE_DIR/$page/$line.svg").apply { parentFile.mkdirs() }
                    val log = ByteArrayOutputStream()
                    val status = svg.outputStream().use { image ->
                        runPlantUml(engine, dot, root.resolve(page).parentFile, listOf("-pipe"), source, image, log)
                    }
                    if (status == 0) null else PlantUmlError(page, line, "PlantUML cannot render the fence: $log")
                }
            }

        errors.forEach { logger.warn("PlantUML: ${it.source}:${it.line ?: "?"}: ${it.message}") }
        PlantUmlReport(errors, engine.name.lowercase()).write(reportFile.get().asFile)
    }

    private fun renderDirectory(
        directory: String,
        paths: List<String>,
        output: String,
        engine: DiagramLayout,
        dot: String?,
    ): List<PlantUmlError> {
        val log = ByteArrayOutputStream()
        val status = runPlantUml(engine, dot, repositoryRoot.get().asFile, listOf("-o", output) + paths, null, log, log)

        val text = log.toString(Charsets.UTF_8)
        val errors = ERROR.findAll(text).map { match ->
            val (line, source) = match.destructured
            PlantUmlError(source.trim(), line.toInt(), "PlantUML cannot render the diagram, see the SVG for the error")
        }.toList()

        if (status != 0 && errors.isEmpty()) {
            return listOf(
                PlantUmlError(
                    directory.ifEmpty {
                        "."
                    },
                    null,
                    "PlantUML exited with ${status}: $text"
                )
            )
        }

        return errors
    }

    private fun runPlantUml(
        engine: DiagramLayout,
        dot: String?,
        directory: File,
        arguments: List<String>,
        source: String?,
        output: OutputStream,
        log: ByteArrayOutputStream,
    ): Int = execOperations.javaexec {
        classpath(plantUmlClasspath())
        mainClass.set(MAIN_CLASS)
        workingDir = directory
        jvmArgs("-Djava.awt.headless=true", "-Dfile.encoding=UTF-8")
        if (engine == DiagramLayout.DOT && dot != null) environment("GRAPHVIZ_DOT", dot)
        args("-tsvg", "-charset", "UTF-8")
        if (engine == DiagramLayout.SMETANA) args("-Playout=smetana")
        args(arguments)
        if (source != null) standardInput = source.byteInputStream()
        standardOutput = output
        errorOutput = log
        isIgnoreExitValue = true
    }.exitValue

    internal companion object {
        const val INLINE_DIR = "inline"
        const val MAIN_CLASS = "net.sourceforge.plantuml.Run"
        const val SVG_DIR = "svg"
        private val ERROR = Regex("Error line (\\d+) in file: (.+)")
    }
}
