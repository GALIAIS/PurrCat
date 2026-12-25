package com.galiais.agent

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import com.galiais.agent.ui.InlineMathFormatter
import com.galiais.agent.ui.InlineRenderConfig
import com.galiais.agent.ui.ParagraphSegment
import com.galiais.agent.ui.ParsedHtmlBlock
import com.galiais.agent.ui.RenderedBlock
import com.galiais.agent.ui.RenderedTableCell
import com.galiais.agent.ui.RenderedTableRow
import com.galiais.agent.ui.buildMarkdownInlineAnnotatedString
import com.galiais.agent.ui.classifyHtmlBlock
import com.galiais.agent.ui.computeStringTableColumnWidthsDp
import com.galiais.agent.ui.computeTableColumnWidthsDp
import com.galiais.agent.ui.decodeHtmlEntities
import com.galiais.agent.ui.expandTableColumnWidthsToFill
import com.galiais.agent.ui.extractCalloutHeader
import com.galiais.agent.ui.groupMarkdownBlocks
import com.galiais.agent.ui.parseInlineMarkdownFragment
import com.galiais.agent.ui.parseMarkdownDoc
import com.galiais.agent.ui.protectMathInMarkdown
import com.galiais.agent.ui.repairStreamingMarkdownTail
import com.galiais.agent.ui.resolveTableColumnWidthsDp
import com.galiais.agent.ui.splitMarkdownVirtualChunksIndexed
import com.galiais.agent.ui.splitParagraphDisplayMath
import com.galiais.agent.ui.splitStreamingMarkdownBlocks
import com.galiais.agent.ui.tableSortIndicatorExtraWidthDp
import java.io.File
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.node.BlockQuote
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownRichRenderingTest {

    private fun testConfig(
        renderMath: Boolean = true,
        mathContext: com.galiais.agent.ui.ProtectedMarkdown? = null,
        openedUrls: MutableList<String>? = null,
        openedFiles: MutableList<Pair<String, String?>>? = null,
        openedImages: MutableList<Pair<String, String>>? = null,
    ) = InlineRenderConfig(
        codeBg = Color(0xFFEEEEEE),
        codeFg = Color(0xFF111111),
        kbdBg = Color(0xFFDDDDDD),
        mathBg = Color(0xFFEDE7F6),
        mathFg = Color(0xFF111111),
        markBg = Color(0xFFFFF59D),
        markFg = Color(0xFF111111),
        linkColor = Color(0xFF1A73E8),
        mutedColor = Color(0xFF666666),
        subtleColor = Color(0xFF888888),
        surfaceBg = Color.White,
        dark = false,
        renderMath = renderMath,
        mathContext = mathContext,
        fileLinkHandler = openedFiles?.let { list -> { p, l -> list += (p to l) } },
        openUrl = openedUrls?.let { list -> { u -> list += u } },
        openImage = openedImages?.let { list -> { d, a -> list += (d to a) } },
    )

    private fun Node.childList(): List<Node> = generateSequence(firstChild) { it.next }.toList()

    private fun firstTableRows(markdown: String, renderMath: Boolean = true): Pair<List<List<TableCell>>, com.galiais.agent.ui.ProtectedMarkdown> {
        val parsed = parseMarkdownDoc(markdown, renderMath)
        val table = parsed.document.childList().filterIsInstance<TableBlock>().first()
        val rows = table.childList()
            .flatMap { it.childList() }
            .filterIsInstance<TableRow>()
            .map { r -> r.childList().filterIsInstance<TableCell>() }
        return rows to parsed.protectedMath
    }

    @Test
    fun tableBrVariantsRenderAsNewlinesWhileEscapedAndCodeRemainLiteral() {
        val md = """
            | 写法 | 效果 |
            | --- | --- |
            | 基础 | 第一行<br>第二行<br/>第三行<br />第四行<BR>第五行</br>第六行 |
            | 转义 | `<br>` 与 \<br\> 与 &lt;br&gt; |
        """.trimIndent()
        val (rows, mathCtx) = firstTableRows(md)
        val cfg = testConfig(mathContext = mathCtx)

        val renderedBr = buildMarkdownInlineAnnotatedString(rows[1][1].childList(), cfg).text
        assertEquals("第一行\n第二行\n第三行\n第四行\n第五行\n第六行", renderedBr)
        assertFalse(renderedBr.contains("<br", ignoreCase = true))

        val renderedLiteral = buildMarkdownInlineAnnotatedString(rows[2][1].childList(), cfg).text
        assertTrue(renderedLiteral.contains("<br>"))
        assertEquals("\u00A0<br>\u00A0 与 <br> 与 <br>", renderedLiteral)
    }

    @Test
    fun brFollowedBySourceNewlineDoesNotProduceDoubleNewline() {
        val parsed = parseMarkdownDoc("第一行<br>\n第二行<br><br>第三行", renderMath = true)
        val para = parsed.document.firstChild as Paragraph
        val rendered = buildMarkdownInlineAnnotatedString(para.childList(), testConfig(mathContext = parsed.protectedMath)).text
        assertEquals("第一行\n第二行\n\n第三行", rendered)
    }

    @Test
    fun inlineHtmlFormattingLinksListsCheckboxesAndCommentsRenderInTableCells() {
        val urls = mutableListOf<String>()
        val files = mutableListOf<Pair<String, String?>>()
        val imgs = mutableListOf<Pair<String, String>>()
        val md = """
            | 项目 | 富文本内容 |
            | --- | --- |
            | 样式 | <b>粗体</b> <i>斜体</i> <u>下划线</u> <del>删除</del> <kbd>Ctrl</kbd> H<sub>2</sub>O x<sup>2</sup> <mark>高亮</mark> <span style="color:#D93025">警告</span><!-- hidden --> |
            | 列表 | <ul><li>第一项</li><li>第二项</li></ul> |
            | 编号 | <ol start="3"><li>步骤三</li><li>步骤四</li></ol> |
            | 链接 | <a href="https://example.com/docs">官网</a> 与 <a href="file:///home/agent/a.kt#L12">a.kt</a> 与 <img src="shot.png" alt="截图"/> |
            | 任务 | <input type="checkbox" checked disabled>已完成<br><input type="checkbox">待办 |
        """.trimIndent()
        val (rows, mathCtx) = firstTableRows(md)
        val cfg = testConfig(mathContext = mathCtx, openedUrls = urls, openedFiles = files, openedImages = imgs)

        val styleCell = buildMarkdownInlineAnnotatedString(rows[1][1].childList(), cfg)
        assertFalse("Raw HTML tag leaked: ${styleCell.text}", styleCell.text.contains('<'))
        assertFalse("Comment leaked: ${styleCell.text}", styleCell.text.contains("hidden"))
        assertTrue(styleCell.text.contains("粗体"))
        assertTrue(styleCell.text.contains("H2O"))
        assertTrue(styleCell.text.contains("x2"))
        assertTrue(styleCell.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
        assertTrue(styleCell.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
        assertTrue(styleCell.spanStyles.any { it.item.textDecoration == TextDecoration.Underline })
        assertTrue(styleCell.spanStyles.any { it.item.textDecoration == TextDecoration.LineThrough })
        assertTrue(styleCell.spanStyles.any { it.item.baselineShift == BaselineShift(-0.22f) })
        assertTrue(styleCell.spanStyles.any { it.item.baselineShift == BaselineShift(0.32f) })

        val ulText = buildMarkdownInlineAnnotatedString(rows[2][1].childList(), cfg).text
        assertEquals("• 第一项\n• 第二项", ulText)

        val olText = buildMarkdownInlineAnnotatedString(rows[3][1].childList(), cfg).text
        assertEquals("3. 步骤三\n4. 步骤四", olText)

        val linkCell = buildMarkdownInlineAnnotatedString(rows[4][1].childList(), cfg)
        assertEquals("官网 与 a.kt 与 [截图]", linkCell.text)
        val linkAnns = linkCell.getLinkAnnotations(0, linkCell.length)
        assertEquals(3, linkAnns.size)
        assertEquals("https://example.com/docs", (linkAnns[0].item as LinkAnnotation.Url).url)
        assertEquals("file:file:///home/agent/a.kt#L12", (linkAnns[1].item as LinkAnnotation.Clickable).tag)
        assertEquals("image:shot.png", (linkAnns[2].item as LinkAnnotation.Clickable).tag)

        val taskText = buildMarkdownInlineAnnotatedString(rows[5][1].childList(), cfg).text
        assertEquals("☑ 已完成\n☐ 待办", taskText)
    }

    @Test
    fun genericTypesAndCliPlaceholdersAreNeverStrippedAsHtml() {
        val md = "使用 List<String>、Optional<B>、Node<P> 与 git checkout <branch> 和 pass <input> here"
        val parsed = parseMarkdownDoc(md, renderMath = true)
        val para = parsed.document.firstChild as Paragraph
        val rendered = buildMarkdownInlineAnnotatedString(para.childList(), testConfig(mathContext = parsed.protectedMath)).text
        assertEquals(md, rendered)
    }

    @Test
    fun overlappingMalformedInlineHtmlAndMarkdownNeverCrashes() {
        val md = "<b>粗体 *斜体</b> 继续* 和 </span>孤立标签"
        val parsed = parseMarkdownDoc(md, renderMath = true)
        val para = parsed.document.firstChild as Paragraph
        val rendered = buildMarkdownInlineAnnotatedString(para.childList(), testConfig(mathContext = parsed.protectedMath))
        assertEquals("粗体 斜体 继续 和 孤立标签", rendered.text)
    }

    @Test
    fun tableColumnWidthsMeasureLongestLineNotSumOfBrLines() {
        val md = """
            | 短列 | 多行短项 |
            | --- | --- |
            | A | 行1<br>行2<br>行3<br>行4<br>行5<br>行6 |
        """.trimIndent()
        val (rows, mathCtx) = firstTableRows(md)
        val renderedRows = rows.mapIndexed { idx, cells ->
            RenderedTableRow(
                cells = cells.map { RenderedTableCell(it, idx == 0, TextAlign.Start) },
                isHeaderRow = idx == 0,
            )
        }
        val widths = computeTableColumnWidthsDp(renderedRows, mathContext = mathCtx)
        assertEquals(2, widths.size)
        // "多行短项" 宽 8，每行 "行1" 宽 3，列宽应紧凑而不是按 6 行总和撑爆到 260dp
        assertTrue("Expected compact multi-line column width, got ${widths[1]}", widths[1] < 130f)
    }

    @Test
    fun htmlBlockClassifierHandlesCommentsHrBrPreTableImageFragmentAndRawXmlFallback() {
        assertEquals(ParsedHtmlBlock.Empty, classifyHtmlBlock("<!-- only comment -->"))
        assertEquals(ParsedHtmlBlock.Empty, classifyHtmlBlock("<a id=\"top\"></a>"))
        assertEquals(ParsedHtmlBlock.HorizontalRule, classifyHtmlBlock("<hr/>"))
        assertEquals(ParsedHtmlBlock.LineBreaks(2), classifyHtmlBlock("<br><br/>"))

        val pre = classifyHtmlBlock("<pre><code class=\"language-kotlin\">val ok = a &lt; b &amp;&amp; c &gt; 0</code></pre>")
        assertTrue(pre is ParsedHtmlBlock.CodeSnippet)
        pre as ParsedHtmlBlock.CodeSnippet
        assertEquals("kotlin", pre.language)
        assertEquals("val ok = a < b && c > 0", pre.code)

        val tbl = classifyHtmlBlock(
            """
            <table>
              <thead><tr><th>模块</th><th align="right">耗时</th></tr></thead>
              <tbody><tr><td>解析器</td><td style="text-align:center">12ms<br/>稳定</td></tr></tbody>
            </table>
            """.trimIndent(),
        )
        assertTrue(tbl is ParsedHtmlBlock.HtmlTable)
        tbl as ParsedHtmlBlock.HtmlTable
        assertEquals(2, tbl.rows.size)
        assertTrue(tbl.rows[0].isHeaderRow)
        assertEquals(TextAlign.End, tbl.rows[0].cells[1].alignment)
        assertEquals(TextAlign.Center, tbl.rows[1].cells[1].alignment)
        assertEquals("12ms<br/>稳定", tbl.rows[1].cells[1].content)

        val img = classifyHtmlBlock("<p align=\"center\"><img src=\"preview.png\" alt=\"效果\"/></p>")
        assertTrue(img is ParsedHtmlBlock.ImageBlock)
        img as ParsedHtmlBlock.ImageBlock
        assertEquals("preview.png", img.src)
        assertEquals("效果", img.alt)
        assertEquals(TextAlign.Center, img.align)

        val frag = classifyHtmlBlock("<h3 align=\"center\">总览</h3><p>第一行<br>第二行</p>")
        assertTrue(frag is ParsedHtmlBlock.RichFragment)
        frag as ParsedHtmlBlock.RichFragment
        assertEquals(2, frag.items.size)
        assertEquals(3, frag.items[0].headingLevel)
        assertEquals(TextAlign.Center, frag.items[0].align)

        assertTrue(classifyHtmlBlock("<!DOCTYPE html><html><body>hi</body></html>") is ParsedHtmlBlock.RawCodeFallback)
        assertTrue(classifyHtmlBlock("<LinearLayout android:layout_width=\"match_parent\"/>") is ParsedHtmlBlock.RawCodeFallback)
    }

    @Test
    fun groupMarkdownBlocksMergesSingleAndMultiBlockDetails() {
        val multiMd = """
            <details open>
            <summary><b>详细指标</b></summary>

            | 项 | 值 |
            | --- | --- |
            | QPS | 1200<br>峰值 |

            </details>
        """.trimIndent()
        val parsedMulti = parseMarkdownDoc(multiMd, renderMath = true)
        val groupedMulti = groupMarkdownBlocks(parsedMulti.document.childList())
        assertEquals(1, groupedMulti.size)
        val detailsMulti = groupedMulti[0] as RenderedBlock.Details
        assertEquals("<b>详细指标</b>", detailsMulti.summaryMarkdown)
        assertTrue(detailsMulti.initiallyOpen)
        assertTrue(detailsMulti.bodyNodes.any { it is TableBlock })

        val singleMd = "<details>\n<summary>折叠标题</summary>\n正文第一行<br>正文第二行\n</details>"
        val parsedSingle = parseMarkdownDoc(singleMd, renderMath = true)
        val groupedSingle = groupMarkdownBlocks(parsedSingle.document.childList())
        assertEquals(1, groupedSingle.size)
        val detailsSingle = groupedSingle[0] as RenderedBlock.Details
        assertEquals("折叠标题", detailsSingle.summaryMarkdown)
        assertFalse(detailsSingle.initiallyOpen)
        assertEquals("正文第一行<br>正文第二行", detailsSingle.leadingBodyMarkdown)
    }

    @Test
    fun mathProtectionFixesBackslashDelimitersSubscriptsCodeSpansAndTableCurrency() {
        val md = """
            行内公式 \(a_1 + b_2\) 与 ${'$'}x_1 + x_2${'$'}，代码 `\[raw\]` 和 `${'$'}${'$'}code${'$'}${'$'}` 保持原样。

            **结论** 见 [文档](https://example.com)<br>\[E = mc^2\]<br>完成。

            | 套餐 | 月费 | 公式 |
            | --- | --- | --- |
            | Pro | ${'$'}20/月 | \(x_1 + y_2\)<br>${'$'}\alpha_1 \le \beta_2${'$'} |
            | Team | ${'$'}200/年 | ${'$'}5元到${'$'}10元 |
        """.trimIndent()
        val parsed = parseMarkdownDoc(md, renderMath = true)
        val blocks = parsed.document.childList()
        val cfg = testConfig(mathContext = parsed.protectedMath, openedUrls = mutableListOf())

        // 第 1 段：\(a_1 + b_2\) 与 $x_1 + x_2$ 均渲染为美观 Unicode，行内代码内原样保留
        val p1 = buildMarkdownInlineAnnotatedString((blocks[0] as Paragraph).childList(), cfg).text
        assertTrue("Expected a₁ + b₂ in: $p1", p1.contains("a₁ + b₂"))
        assertTrue("Expected x₁ + x₂ in: $p1", p1.contains("x₁ + x₂"))
        assertTrue("Expected literal \\[raw\\] in: $p1", p1.contains("\\[raw\\]"))
        assertTrue("Expected literal \$\$code\$\$ in: $p1", p1.contains("\$\$code\$\$"))

        // 第 2 段：\[E = mc^2\] 拆为 DisplayMath 且前后粗体/链接不丢失
        val segs = splitParagraphDisplayMath(blocks[1] as Paragraph, parsed.protectedMath)
        assertEquals(3, segs.size)
        assertTrue(segs[0] is ParagraphSegment.InlineNodes)
        val beforeRendered = buildMarkdownInlineAnnotatedString((segs[0] as ParagraphSegment.InlineNodes).nodes, cfg)
        assertTrue(beforeRendered.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
        assertEquals(1, beforeRendered.getLinkAnnotations(0, beforeRendered.length).size)
        assertEquals("E = mc^2", (segs[1] as ParagraphSegment.DisplayMath).tex)

        // 第 3 块表格：货币 $20/月、$200/年、$5元到$10元不被误判为公式，公式列正确渲染换行与下标
        val table = blocks[2] as TableBlock
        val tableRows = table.childList().flatMap { it.childList() }.filterIsInstance<TableRow>()
            .map { r -> r.childList().filterIsInstance<TableCell>() }
        assertEquals("\$20/月", buildMarkdownInlineAnnotatedString(tableRows[1][1].childList(), cfg).text)
        assertEquals("\$200/年", buildMarkdownInlineAnnotatedString(tableRows[2][1].childList(), cfg).text)
        assertEquals("\$5元到\$10元", buildMarkdownInlineAnnotatedString(tableRows[2][2].childList(), cfg).text)
        val mathCell = buildMarkdownInlineAnnotatedString(tableRows[1][2].childList(), cfg).text
        assertTrue("Expected x₁ + y₂ in: $mathCell", mathCell.contains("x₁ + y₂"))
        assertTrue("Expected α₁ ≤ β₂ in: $mathCell", mathCell.contains("α₁ ≤ β₂"))
        assertTrue("Expected newline in math cell: $mathCell", mathCell.contains('\n'))

        // 数学排版器新增命令验证
        assertEquals("∛8", InlineMathFormatter.toPrettyUnicode("\\sqrt[3]{8}"))
        assertEquals("a\nb", InlineMathFormatter.toPrettyUnicode("a\\\\b"))
        assertEquals("{x} ‖v‖ ∴ 90°", InlineMathFormatter.toPrettyUnicode("\\{x\\} \\|v\\| \\therefore 90\\degree"))
        assertTrue(protectMathInMarkdown("纯文本无公式", enabled = true).mathItems.isEmpty())
    }

    @Test
    fun calloutPreservesLinksBoldAndBrOnFirstParagraph() {
        val files = mutableListOf<Pair<String, String?>>()
        val md = """
            > [!IMPORTANT]
            > 已更新 **[Markdown.kt](file:///home/agent/Markdown.kt#L10)**<br>支持表格内换行
        """.trimIndent()
        val parsed = parseMarkdownDoc(md, renderMath = true)
        val quote = parsed.document.firstChild as BlockQuote
        val header = extractCalloutHeader(quote)
        assertNotNull(header)
        assertEquals("IMPORTANT", header!!.type)
        val firstPara = quote.firstChild as Paragraph
        val rendered = buildMarkdownInlineAnnotatedString(
            nodes = firstPara.childList(),
            cfg = testConfig(mathContext = parsed.protectedMath, openedFiles = files),
            stripLeadingChars = header.stripPrefixChars,
            stripLeadingBreakAfterStrip = true,
        )
        assertEquals("已更新 Markdown.kt\n支持表格内换行", rendered.text)
        assertTrue(rendered.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
        val links = rendered.getLinkAnnotations(0, rendered.length)
        assertEquals(1, links.size)
        assertEquals("file:file:///home/agent/Markdown.kt#L10", (links[0].item as LinkAnnotation.Clickable).tag)
    }

    @Test
    fun bareUrlAutolinksAndEntityDecoderWorkCleanly() {
        val urls = mutableListOf<String>()
        val md = "请查阅 https://en.wikipedia.org/wiki/Compose_(Android)。以及 (https://example.com/a) 和 `https://not-a-link.test`"
        val parsed = parseMarkdownDoc(md, renderMath = true)
        val para = parsed.document.firstChild as Paragraph
        val rendered = buildMarkdownInlineAnnotatedString(para.childList(), testConfig(mathContext = parsed.protectedMath, openedUrls = urls))
        val links = rendered.getLinkAnnotations(0, rendered.length).map { (it.item as LinkAnnotation.Url).url }
        assertEquals(listOf("https://en.wikipedia.org/wiki/Compose_(Android)", "https://example.com/a"), links)
        assertEquals("A & B | C → D\u00A0😀", decodeHtmlEntities("A &amp; B &#124; C &rarr; D&nbsp;&#x1F600;"))
    }

    @Test
    fun streamingTailHidesIncompleteInlineHtmlAndChunkSplitPreservesDetailsAndHtmlTables() {
        assertEquals("| A | 第一行", repairStreamingMarkdownTail("| A | 第一行<br"))
        assertEquals("| A | 第一行", repairStreamingMarkdownTail("| A | 第一行<br/"))
        assertEquals("| A | 第一行", repairStreamingMarkdownTail("| A | 第一行</br"))
        assertEquals("<b>重点", repairStreamingMarkdownTail("<b>重点</b"))
        assertEquals("状态：", repairStreamingMarkdownTail("状态：<span style=\"color:red"))
        assertEquals("正文 ", repairStreamingMarkdownTail("正文 <!-- 未闭合注释"))
        // 泛型与行内代码不受影响
        assertEquals("类型 List<String", repairStreamingMarkdownTail("类型 List<String"))
        assertEquals("示例 `<br`", repairStreamingMarkdownTail("示例 `<br"))

        val longDetails = buildString {
            append("<details>\n<summary>详情</summary>\n\n")
            repeat(8) { append("这是一段较长的折叠正文内容，用于验证流式切块与虚拟切片都不会把 details 拦腰截断。\n\n") }
            append("</details>\n\n后续普通段落内容。")
        }
        val streamSplit = splitStreamingMarkdownBlocks(longDetails, targetFrozenBlockChars = 120)
        assertTrue(streamSplit.frozenBlocks.all { b ->
            val opens = Regex("<details\\b").findAll(b).count()
            val closes = Regex("</details>").findAll(b).count()
            opens == closes
        })
        val chunks = splitMarkdownVirtualChunksIndexed(longDetails.repeat(2), targetChunkChars = 200)
        assertTrue(chunks.all { (_, c) ->
            val opens = Regex("<details\\b").findAll(c).count()
            val closes = Regex("</details>").findAll(c).count()
            opens == closes
        })
    }

    @Test
    fun inlineFragmentParserHandlesHtmlBlockStartingTagsAndBrSpaceTrimming() {
        val (ulNode, ulMath) = parseInlineMarkdownFragment("<ul><li>__重点__</li><li>`code`</li></ul>", renderMath = true)
        val ulRendered = buildMarkdownInlineAnnotatedString(ulNode.childList(), testConfig(mathContext = ulMath))
        assertEquals("• 重点\n• \u00A0code\u00A0", ulRendered.text)
        assertTrue(ulRendered.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })

        val (pNode, pMath) = parseInlineMarkdownFragment("<p>第一段</p><p>第二段</p>", renderMath = true)
        val pRendered = buildMarkdownInlineAnnotatedString(pNode.childList(), testConfig(mathContext = pMath)).text
        assertEquals("第一段\n\n第二段", pRendered)

        val (brNode, brMath) = parseInlineMarkdownFragment("第一行 <br> 第二行<br>&nbsp;保留缩进", renderMath = true)
        val brRendered = buildMarkdownInlineAnnotatedString(brNode.childList(), testConfig(mathContext = brMath)).text
        assertEquals("第一行 \n第二行\n\u00A0保留缩进", brRendered)
    }

    @Test
    fun cjkPunctuationBoldFlankingRendersAsBoldWithoutAffectingCodeBlocks() {
        val md = """
            并支持一键**「预览任务进度」**/**「预览审批卡片」**即时测试，在**《设计规范》**中也可使用**（自动）**与普通**加粗**。行内代码 `一键**「保留原样」**` 不受影响。

            ```markdown
            一键**「代码块内保留原样」**
            ```
        """.trimIndent()
        val parsed = parseMarkdownDoc(md, renderMath = true)
        val blocks = parsed.document.childList()
        val cfg = testConfig(mathContext = parsed.protectedMath)

        val p1 = buildMarkdownInlineAnnotatedString((blocks[0] as Paragraph).childList(), cfg)
        assertFalse("Unexpected stray ** in rendered CJK bold text: ${p1.text}", p1.text.replace("\u00A0一键**「保留原样」**\u00A0", "").contains("**"))
        assertTrue(p1.text.contains("并支持一键「预览任务进度」/「预览审批卡片」即时测试"))
        assertTrue(p1.text.contains("一键**「保留原样」**"))
        val boldTexts = p1.spanStyles
            .filter { it.item.fontWeight == FontWeight.SemiBold }
            .map { p1.text.substring(it.start, it.end) }
        assertTrue("Missing bold 「预览任务进度」 in $boldTexts", boldTexts.any { it.contains("「预览任务进度」") })
        assertTrue("Missing bold 「预览审批卡片」 in $boldTexts", boldTexts.any { it.contains("「预览审批卡片」") })
        assertTrue("Missing bold 《设计规范》 in $boldTexts", boldTexts.any { it.contains("《设计规范》") })
        assertTrue("Missing bold （自动） in $boldTexts", boldTexts.any { it.contains("（自动）") })
        assertTrue("Missing normal bold 加粗 in $boldTexts", boldTexts.any { it.contains("加粗") })

        val fence = blocks[1] as org.commonmark.node.FencedCodeBlock
        assertTrue(fence.literal.contains("一键**「代码块内保留原样」**"))
    }

    @Test
    fun narrowTablesExpandProportionallyToFillCardWidthWhileWideTablesPreserveScrollWidths() {
        val rawNarrow = listOf(96f, 88f, 116f)
        val expanded = expandTableColumnWidthsToFill(rawNarrow, 360f)
        assertEquals(3, expanded.size)
        assertEquals(360f, expanded.sum(), 0.01f)
        assertTrue(expanded[2] > expanded[0] && expanded[0] > expanded[1])
        assertTrue(expanded.zip(rawNarrow).all { (after, before) -> after >= before })

        // 宽表不压缩，保留原有列宽以支持横向平滑滚动
        val rawWide = listOf(180f, 220f, 190f)
        assertEquals(rawWide, expandTableColumnWidthsToFill(rawWide, 360f))

        // 纯文本表格（CSV / SDUI / SQLite）内容测量 + 满宽扩展
        val csvWidths = computeStringTableColumnWidthsDp(
            headers = listOf("调用方式", "每秒价格", "生成 10 秒视频"),
            rows = listOf(
                listOf("实时 API", "$0.08/秒", "$0.80"),
                listOf("批量 Batch API", "$0.05/秒", "$0.50"),
            ),
            fontScale = 1f,
        )
        assertEquals(3, csvWidths.size)
        assertTrue(csvWidths[0] > csvWidths[1])
        val filledCsv = expandTableColumnWidthsToFill(csvWidths, 390f)
        assertEquals(390f, filledCsv.sum(), 0.01f)
    }

    @Test
    fun tableColumnsAutoWidenForSortIconWithoutInflatingAlreadyWideColumns() {
        val md = """
            | ID | Raw NLL | Raw RPS | Raw ECE (校准) |
            | :---: | :---: | :---: | :---: |
            | 1 | `0.3077` | `0.0733` | `0.0287` |
            | 2 | `0.3091` | `0.0739` | `0.0221` (全轮最佳) |
        """.trimIndent()
        val parsed = parseMarkdownDoc(md, renderMath = true)
        val table = parsed.document.childList().filterIsInstance<TableBlock>().first()
        val rows = table.childList()
            .flatMap { it.childList() }
            .filterIsInstance<TableRow>()
            .mapIndexed { idx, row ->
                val cells = row.childList().filterIsInstance<TableCell>().map { cell ->
                    RenderedTableCell(node = cell, isHeader = cell.isHeader, alignment = TextAlign.Center)
                }
                RenderedTableRow(cells = cells, isHeaderRow = idx == 0 || cells.any { it.isHeader })
            }

        val base = computeTableColumnWidthsDp(rows, mathContext = parsed.protectedMath, fontScale = 1f)
        val sortedRps = computeTableColumnWidthsDp(rows, mathContext = parsed.protectedMath, fontScale = 1f, sortedCol = 2)
        val sortedEce = computeTableColumnWidthsDp(rows, mathContext = parsed.protectedMath, fontScale = 1f, sortedCol = 3)
        val sortedId = computeTableColumnWidthsDp(rows, mathContext = parsed.protectedMath, fontScale = 1f, sortedCol = 0)

        // Tight column ("Raw RPS" with 0.0733 body) automatically widens when sort icon appears
        assertTrue("Sorted Raw RPS column should expand (${sortedRps[2]} vs ${base[2]})", sortedRps[2] > base[2] + 5f)
        assertEquals(base[1], sortedRps[1], 0.01f)
        assertEquals(base[3], sortedRps[3], 0.01f)
        // Column whose body ("0.0221 (全轮最佳)") already gives spare width does not bloat needlessly
        assertEquals(base[3], sortedEce[3], 0.01f)
        // Tiny column ("ID") within minColDp floor already has room for the sort icon
        assertEquals(base[0], sortedId[0], 0.01f)

        // Pure string table auto-widening (CSV / SDUI)
        val csvBase = computeStringTableColumnWidthsDp(
            headers = listOf("ID", "Raw RPS", "Notes"),
            rows = listOf(listOf("1", "0.0733", "Long explanation column")),
            minColDp = 84f,
            maxColDp = 240f,
            fontScale = 1f,
        )
        val csvSortedRps = computeStringTableColumnWidthsDp(
            headers = listOf("ID", "Raw RPS", "Notes"),
            rows = listOf(listOf("1", "0.0733", "Long explanation column")),
            minColDp = 84f,
            maxColDp = 240f,
            fontScale = 1f,
            sortedCol = 1,
        )
        assertTrue("CSV sorted column should expand (${csvSortedRps[1]} vs ${csvBase[1]})", csvSortedRps[1] > csvBase[1] + 5f)
        assertEquals(csvBase[2], csvSortedRps[2], 0.01f)

        // Exact measured header + dynamic icon resolution (Compose TextMeasurer path)
        val sortExtra = tableSortIndicatorExtraWidthDp(1f) // 4dp gap + 12dp icon = 16dp
        assertEquals(16f, sortExtra, 0.01f)
        val measuredHeaders = listOf(14f, 54f, 112f, 320f)
        val baseWidths = listOf(72f, 87.2f, 183f, 260f)
        val resolvedUnsorted = resolveTableColumnWidthsDp(
            baseWidthsDp = baseWidths,
            measuredHeaderWidthsDp = measuredHeaders,
            horizontalPaddingDp = 24f,
            maxHeaderColDp = 260f,
        )
        assertEquals(72f, resolvedUnsorted[0], 0.01f)
        assertEquals(87.2f, resolvedUnsorted[1], 0.01f)
        assertEquals(183f, resolvedUnsorted[2], 0.01f)
        assertEquals(260f, resolvedUnsorted[3], 0.01f)

        val resolvedSortedRps = resolveTableColumnWidthsDp(
            baseWidthsDp = baseWidths,
            measuredHeaderWidthsDp = measuredHeaders,
            horizontalPaddingDp = 24f,
            extraHeaderWidthsDp = listOf(0f, sortExtra, 0f, 0f),
            maxHeaderColDp = 260f,
        )
        // 54 (text) + 24 (pad) + 2 (safety) + 16 (icon) = 96dp > 87.2dp
        assertEquals(96f, resolvedSortedRps[1], 0.01f)
        assertEquals(183f, resolvedSortedRps[2], 0.01f)

        // Even a capped multi-line header still reserves dedicated width for the trailing icon
        val resolvedSortedLong = resolveTableColumnWidthsDp(
            baseWidthsDp = baseWidths,
            measuredHeaderWidthsDp = measuredHeaders,
            horizontalPaddingDp = 24f,
            extraHeaderWidthsDp = listOf(0f, 0f, 0f, sortExtra),
            maxHeaderColDp = 260f,
        )
        assertEquals(276f, resolvedSortedLong[3], 0.01f)

        // Narrow table expansion preserves the widened sorted column while still filling container width
        val narrowFilled = expandTableColumnWidthsToFill(listOf(72f, resolvedSortedRps[1]), 320f)
        assertEquals(320f, narrowFilled.sum(), 0.01f)
        assertTrue(narrowFilled[1] >= resolvedSortedRps[1])
    }

    @Test
    fun sortableTablesUseMeasuredHeaderWidthsAndDedicatedSortIndicators() {
        fun readUi(path: String): String {
            val candidates = listOf(
                File("src/main/java/com/galiais/agent/ui/$path"),
                File("app/src/main/java/com/galiais/agent/ui/$path"),
            )
            return candidates.first { it.isFile }.readText()
        }
        val markdown = readUi("Markdown.kt")
        val unified = markdown.substringAfter("private fun UnifiedTableView(").substringBefore("fun CodeBlock(")
        assertTrue(unified.contains("rememberMeasuredTableHeaderWidthsDp("))
        assertTrue(unified.contains("resolveTableColumnWidthsDp("))
        assertTrue(unified.contains("TableSortIndicator("))
        assertTrue(unified.contains("Alignment.CenterHorizontally"))

        val rich = readUi("RichInlineRenderer.kt")
        val csvCard = rich.substringAfter("fun InlineCsvTableCard(").substringBefore("fun InlineImageCard(")
        assertTrue(csvCard.contains("rememberMeasuredPlainTableHeaderWidthsDp("))
        assertTrue(csvCard.contains("resolveTableColumnWidthsDp("))
        assertTrue(csvCard.contains("TableSortIndicator("))
        assertFalse(csvCard.contains("\"\$h\$marker\""))

        val sdui = readUi("SduiExtendedNodes.kt")
        val sduiTable = sdui.substringAfter("private fun SduiTableNode(").substringBefore("private fun SduiTabsNode(")
        assertTrue(sduiTable.contains("rememberMeasuredPlainTableHeaderWidthsDp("))
        assertTrue(sduiTable.contains("resolveTableColumnWidthsDp("))
        assertTrue(sduiTable.contains("TableSortIndicator("))
        assertFalse(sduiTable.contains("\"\$col\$arrow\""))
    }

    @Test
    fun chartsAndZoomContainersGuardNonFiniteInputsAndPreserveVerticalScroll() {
        fun readUi(path: String): String {
            val candidates = listOf(
                File("src/main/java/com/galiais/agent/ui/$path"),
                File("app/src/main/java/com/galiais/agent/ui/$path"),
            )
            return candidates.first { it.isFile }.readText()
        }
        val charts = readUi("NativeChartsAndViz.kt")
        val zoomBox = charts.substringAfter("fun InteractiveZoomPanBox(")
        assertTrue("InteractiveZoomPanBox must gate single-finger pan so vertical scroll stays free at 1x", zoomBox.contains("pressedCount >= 2 || scale > 1.02f"))
        assertTrue("InteractiveZoomPanBox reset pill should anchor at BottomEnd", zoomBox.contains("Alignment.BottomEnd"))
        assertFalse("InteractiveZoomPanBox must not use unconditional detectTransformGestures", zoomBox.contains("detectTransformGestures"))

        val gauge = charts.substringAfter("fun NativeGaugeChart(").substringBefore("data class NativeDagNode")
        assertTrue("NativeGaugeChart must guard NaN before coerceIn", gauge.contains("if (value.isFinite())"))
        val donut = charts.substringAfter("fun NativeDonutChart(").substringBefore("fun NativeSparkline(")
        assertTrue("NativeDonutChart must filter finite values", donut.contains("it.value.isFinite()"))
        assertTrue("NativeDonutChart must constrain center label inside inner ring", donut.contains("widthIn(max = centerMaxW)"))

        val svgView = readUi("NativeSvgView.kt")
        assertTrue("NativeSvgView must guard picture dimensions against zero", svgView.contains("picture.width.coerceAtLeast(1)"))

        val inline = readUi("RichInlineRenderer.kt")
        assertTrue("Inline artifact bridge must expose dynamic gesture lock", inline.contains("fun onGestureLock(locked: Boolean)"))

        val gitGraph = readUi("GitGraphAndConflictUi.kt")
        assertFalse("GitCommitGraphList must not hardcode Color.White halo in dark mode", gitGraph.contains("drawCircle(Color.White"))
        assertTrue("GitCommitGraphList row must stretch rail via IntrinsicSize.Min", gitGraph.contains("IntrinsicSize.Min"))
    }
}
