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

package io.github.wolfandrei.repodocs.markdown

import io.github.wolfandrei.repodocs.AnchorStyle
import java.util.IdentityHashMap
import org.commonmark.Extension
import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.CustomBlock
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListBlock
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.AttributeProvider
import org.commonmark.renderer.html.HtmlRenderer

/** Heading of a page with the id GitLab gives it. [line] counts from 1. */
internal data class PageHeading(val level: Int, val text: String, val id: String, val line: Int)

/** Link or image of a page as written in the source; [line] counts from 1. */
internal data class PageLink(val destination: String, val line: Int, val image: Boolean)

/** Entry of the table of contents that a page such as `documentation/index.md` forms. */
internal sealed interface OutlineEntry {
    /** A heading that groups the entries after it. */
    data class Group(val title: String) : OutlineEntry

    /** A list item that starts with a link; [destination] is as written on the page. */
    data class Entry(val title: String, val destination: String, val children: List<Entry>) : OutlineEntry
}

/** Text of a page between two headings, for the search index; [heading] is absent before the first heading. */
internal data class PageSection(val heading: PageHeading?, val text: String)

/**
 * A Markdown page parsed with the extensions of GitHub and GitLab Markdown: tables, strikethrough, task lists and
 * autolinks. [path] is relative to the repository root and uses `/`.
 */
internal class MarkdownPage(
    val path: String,
    val source: String,
    anchorStyle: AnchorStyle = AnchorStyle.GITHUB,
    private val contentsHeadings: Set<String> = DEFAULT_CONTENTS_HEADINGS,
) {
    private val document: Node = PARSER.parse(source)
    private val headingOf = IdentityHashMap<Heading, PageHeading>()

    private val fences = mutableListOf<FencedCodeBlock>()
    val diagramBlocks: Map<Int, String> get() = fences.associate { it.line to it.literal }

    val headings: List<PageHeading>
    val links: List<PageLink>

    /**
     * Title from the headings: the first heading of the first level, otherwise the first heading that is not a table
     * of contents (see [isContentsHeading]); `null` for a page without such headings.
     */
    val headingTitle: String?

    /** [headingTitle], or the name of the file without the extension. */
    val title: String

    init {
        val anchors = HeadingAnchors(anchorStyle)
        val headings = mutableListOf<PageHeading>()
        val links = mutableListOf<PageLink>()

        document.accept(object : AbstractVisitor() {
            override fun visit(fencedCodeBlock: FencedCodeBlock) {
                if (fencedCodeBlock.info.trim().substringBefore(' ').equals("puml", ignoreCase = true)) {
                    fences += fencedCodeBlock
                }
            }

            override fun visit(heading: Heading) {
                val text = plainText(heading)
                val pageHeading = PageHeading(heading.level, text, anchors.next(text), heading.line)
                headingOf[heading] = pageHeading
                headings += pageHeading
                visitChildren(heading)
            }

            override fun visit(link: Link) {
                links += PageLink(link.destination, link.line, image = false)
                visitChildren(link)
            }

            override fun visit(image: Image) {
                links += PageLink(image.destination, image.line, image = true)
                visitChildren(image)
            }

            override fun visit(htmlInline: HtmlInline) {
                links += htmlLinks(htmlInline.literal, htmlInline.line)
            }

            override fun visit(htmlBlock: HtmlBlock) {
                links += htmlLinks(htmlBlock.literal, htmlBlock.line)
            }
        })

        this.headings = headings
        this.links = links
        headingTitle = headings.firstOrNull { it.level == 1 }?.text
            ?: headings.firstOrNull { !isContentsHeading(it.text) }?.text
        title = headingTitle ?: path.substringAfterLast('/').removeSuffix(".md")
    }

    /** The actual heading id for a fragment, including a Git hosting link with the user-content prefix. */
    fun headingId(fragment: String): String? {
        if (headings.any { it.id == fragment }) return fragment
        val unprefixed = fragment.removePrefix("user-content-")
        return unprefixed.takeIf { it != fragment && headings.any { heading -> heading.id == unprefixed } }
    }

    /** Keeps the authored URL encoding unless the hosting prefix needs to be removed for the site. */
    fun siteFragment(raw: String): String {
        val decoded = RelativeLink.decode(raw)
        if (!decoded.startsWith("user-content-")) return raw
        return headingId(decoded)?.takeIf { it != decoded } ?: raw
    }

    /** Text of the page split by its headings. */
    fun sections(): List<PageSection> {
        val sections = mutableListOf<PageSection>()
        var heading: PageHeading? = null
        val text = StringBuilder()
        var node = document.firstChild

        while (node != null) {
            if (node is Heading) {
                if (heading != null || text.isNotBlank()) {
                    sections += PageSection(heading, text.toString().trim())
                }
                heading = headingOf[node]
                text.clear()
            } else {
                text.append(plainText(node)).append(' ')
            }
            node = node.next
        }
        if (heading != null || text.isNotBlank()) {
            sections += PageSection(heading, text.toString().trim())
        }

        return sections
    }

    /**
     * Structure of the page as a table of contents: a heading below the first level starts a group, unless it is the
     * heading of a table of contents of the page itself, and each list item with a link to a file of the repository
     * is an entry of its first such link, wherever it stands in the item (`[Usage](usage.md) - ...` and
     * `Then set it up - see [here](usage.md)` alike); the links of a nested list are its children.
     */
    fun outline(): List<OutlineEntry> {
        val entries = mutableListOf<OutlineEntry>()
        var node = document.firstChild

        while (node != null) {
            when (node) {
                is Heading -> {
                    val text = headingOf.getValue(node).text
                    if (node.level > 1 && !isContentsHeading(text)) entries += OutlineEntry.Group(text)
                }

                is ListBlock -> entries += listLinks(node)
            }
            node = node.next
        }

        return entries
    }

    /** Whether [text] is the heading of a table of contents of the page itself, such as «Contents». */
    fun isContentsHeading(text: String): Boolean = contentsHeadings.any { it.equals(text.trim(), ignoreCase = true) }

    /**
     * Number of words of the page outside lists, headings, quotes and code: its own text, as opposed to the text of a
     * page that only lists other pages. A paragraph of links or pictures only does not count.
     */
    fun proseWords(): Int {
        var words = 0
        var node = document.firstChild
        while (node != null) {
            val counts = node is Paragraph && !onlyLinksOrPictures(node) || node is CustomBlock
            if (counts) words += plainText(node).split(WHITESPACE).count { it.isNotBlank() }
            node = node.next
        }
        return words
    }

    private fun onlyLinksOrPictures(paragraph: Paragraph): Boolean =
        generateSequence(paragraph.firstChild) { it.next }.all { child ->
            child is Link || child is Image || child is HtmlInline || child is SoftLineBreak ||
                child is HardLineBreak || child is Text && child.literal.isBlank()
        }

    /**
     * The first link of [paragraph] to another file of the repository: links to an anchor of the page itself and
     * external addresses do not count.
     */
    private fun firstPageLink(paragraph: Paragraph): Link? {
        var found: Link? = null
        paragraph.accept(object : AbstractVisitor() {
            override fun visit(link: Link) {
                if (found == null && !link.destination.startsWith("#") && RelativeLink.resolve(path, link.destination) != null) {
                    found = link
                }
            }
        })
        return found
    }

    private fun listLinks(list: ListBlock): List<OutlineEntry.Entry> {
        val entries = mutableListOf<OutlineEntry.Entry>()
        var item = list.firstChild

        while (item != null) {
            val link = (item.firstChild as? Paragraph)?.let(::firstPageLink)
            val nested = generateSequence(item.firstChild) { it.next }.filterIsInstance<ListBlock>()
                .flatMap { listLinks(it) }
                .toList()
            if (link != null) {
                entries += OutlineEntry.Entry(plainText(link).trim(), link.destination, nested)
            } else {
                entries += nested
            }
            item = item.next
        }

        return entries
    }

    /**
     * HTML of the page with heading ids and with each link destination, including `href` and `src` of inline HTML,
     * replaced by [rewrite]. An inline code outside links and headings becomes a link to [codeLink] of its text, if
     * that gives one. Changes the parsed document, so it is called once.
     */
    fun renderHtml(
        rewrite: (String) -> String,
        codeLink: (String) -> String? = { null },
        diagramLink: (String) -> String? = { null },
        diagramBlock: (Int, String) -> String? = { _, _ -> null },
    ): String {
        fences.forEach { block ->
            val html = diagramBlock(block.line, block.literal) ?: return@forEach
            block.insertBefore(HtmlBlock().apply { literal = html })
            block.unlink()
        }
        val codes = mutableListOf<Code>()
        document.accept(object : AbstractVisitor() {
            override fun visit(code: Code) {
                if (generateSequence(code.parent) { it.parent }.none { it is Link || it is Heading }) codes += code
            }
        })
        codes.forEach { code ->
            val destination = codeLink(code.literal) ?: return@forEach
            val link = Link(destination, null)
            code.insertBefore(link)
            link.appendChild(code)
        }

        document.accept(object : AbstractVisitor() {
            override fun visit(link: Link) {
                val svg = diagramLink(link.destination)
                if (svg != null) {
                    val image = Image(svg, link.title)
                    image.appendChild(Text(plainText(link)))
                    link.insertBefore(image)
                    link.unlink()
                    return
                }
                link.destination = rewrite(link.destination)
                visitChildren(link)
            }

            override fun visit(image: Image) {
                image.destination = diagramLink(image.destination) ?: rewrite(image.destination)
                visitChildren(image)
            }

            override fun visit(htmlInline: HtmlInline) {
                htmlInline.literal = rewriteHtml(htmlInline.literal, rewrite)
            }

            override fun visit(htmlBlock: HtmlBlock) {
                htmlBlock.literal = rewriteHtml(htmlBlock.literal, rewrite)
            }
        })

        val renderer = HtmlRenderer.builder()
            .extensions(EXTENSIONS)
            .attributeProviderFactory {
                AttributeProvider { node, _, attributes ->
                    if (node is Heading) {
                        headingOf[node]?.let { attributes["id"] = it.id }
                    }
                }
            }
            .build()

        return renderer.render(document)
    }

    private val Node.line: Int
        get() = (sourceSpans.firstOrNull()?.lineIndex ?: 0) + 1

    private fun htmlLinks(html: String, line: Int): List<PageLink> {
        return HTML_LINK.findAll(html).map { match ->
            val offset = html.substring(0, match.range.first).count { it == '\n' }
            PageLink(linkValue(match), line + offset, image = match.groupValues[1].equals("src", true))
        }.toList()
    }

    companion object {
        /** Headings of a table of contents of the page: they open no group of the sidebar and give no title. */
        val DEFAULT_CONTENTS_HEADINGS = setOf("Contents", "Table of contents", "Содержание", "Оглавление")

        private val WHITESPACE = Regex("\\s+")

        private val EXTENSIONS: List<Extension> = listOf(
            TablesExtension.create(),
            StrikethroughExtension.create(),
            TaskListItemsExtension.create(),
            AutolinkExtension.create(),
        )

        private val PARSER: Parser = Parser.builder()
            .extensions(EXTENSIONS)
            .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
            .build()

        /**
         * `href` and `src` attributes of HTML in Markdown and of the HTML pages, their value in double quotes, in single
         * quotes or without quotes; see [linkValue].
         */
        internal val HTML_LINK =
            Regex("""\b(href|src)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""", RegexOption.IGNORE_CASE)

        /** The value of an [HTML_LINK] match, whatever its quotes. */
        internal fun linkValue(match: MatchResult): String =
            match.groups[2]?.value ?: match.groups[3]?.value ?: match.groupValues[4]

        /** Replaces each `href` and `src` value of [html] by [rewrite], in the quotes it had. */
        internal fun rewriteHtml(html: String, rewrite: (String) -> String): String {
            return HTML_LINK.replace(html) { match ->
                val attribute = match.groupValues[1]
                val value = rewrite(linkValue(match))
                val quote = when {
                    match.groups[2] != null -> "\""
                    match.groups[3] != null -> "'"
                    else -> ""
                }
                "$attribute=$quote$value$quote"
            }
        }

        /** Text of [node] as GitLab takes it for a heading id: text and code, without HTML tags. */
        internal fun plainText(node: Node): String {
            val text = StringBuilder()
            node.accept(object : AbstractVisitor() {
                override fun visit(textNode: Text) {
                    text.append(textNode.literal)
                }

                override fun visit(code: Code) {
                    text.append(code.literal)
                }

                override fun visit(fencedCodeBlock: FencedCodeBlock) {
                    text.append(fencedCodeBlock.literal)
                }

                override fun visit(indentedCodeBlock: IndentedCodeBlock) {
                    text.append(indentedCodeBlock.literal)
                }

                override fun visit(softLineBreak: SoftLineBreak) {
                    text.append(' ')
                }

                override fun visit(hardLineBreak: HardLineBreak) {
                    text.append(' ')
                }
            })

            return text.toString()
        }
    }
}
