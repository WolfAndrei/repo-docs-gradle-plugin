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

package io.github.wolfandrei.repodocs.plantuml

import io.github.wolfandrei.repodocs.markdown.MarkdownPage
import io.github.wolfandrei.repodocs.markdown.RelativeLink
import io.github.wolfandrei.repodocs.tasks.relativeTo
import java.io.File
import java.io.Serializable
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters

internal data class LinkedDiagramFiles(val sources: List<File>, val includes: List<File>) : Serializable

/** The configuration cache depends on which diagrams are linked, independently of the prose around the links. */
internal abstract class LinkedDiagramsValueSource : ValueSource<LinkedDiagramFiles, LinkedDiagramsValueSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val pages: ConfigurableFileCollection
        val diagrams: ConfigurableFileCollection
        val root: DirectoryProperty
    }

    override fun obtain(): LinkedDiagramFiles {
        val root = parameters.root.get().asFile
        val canonicalRoot = root.canonicalFile
        val pages = parameters.pages.relativeTo(root).map { (path, file) -> MarkdownPage(path, file.readText()) }
        val sources = pages.flatMap { page ->
            page.links.mapNotNull { link ->
                val path = RelativeLink.resolve(page.path, link.destination)?.path ?: return@mapNotNull null
                root.resolve(path).takeIf { path.endsWith(".puml") && it.isFile && it.canonicalFile.startsWith(canonicalRoot) }
            }
        }.distinct().sortedBy { it.path }
        val blocks = pages.associate { it.path to it.diagramBlocks }.filterValues { it.isNotEmpty() }
        val includes = buildList {
            IncludeCheck(root).problems((parameters.diagrams.files + sources).toList(), blocks) { add(it) }
        }
        return LinkedDiagramFiles(sources, includes.sortedBy { it.path })
    }
}
