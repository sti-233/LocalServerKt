package localserver.module

/**
 * TikZ 代码的静态预检，给 AI 用的「画完先自己过一遍」。
 *
 * ## 为什么需要它
 * TikZ 出图的失败方式很糟：页面只显示一个破图图标，要等十几秒（TeX 真的跑过一遍），
 * 而且**同样的错看多少遍都看不出**——`to[A]` 和 `to[ammeter]` 在源码里都是一行普通文本。
 * AI 写错一次就得让人把整段贴回来、再等一轮，来回几次人就烦了。
 *
 * 这里不走真编译（那要起几百 MB 的 TeX 引擎，还得等十几秒），而是把实测过的失败原因
 * 逐条静态扫一遍。覆盖的是「**名字不存在 / 忘了声明库 / 语句没写完**」这三类，
 * 也就是实测里出错最多的三类。语法上写得再怪，只要名字对、库齐、分号在，TeX 基本都能出图。
 *
 * ## 只报前端没自动兜住的问题
 * [knowledge.html](../resources/knowledge.html) 的 `tikzBlockHtml()` 会自动补宏包、
 * 补环境、把中文换成占位符。那些已经被兜住的情况这里**不重复报**——报了只会让 AI
 * 去改一个其实没错的地方。所以这里查的是：元件名、库名、形状缺库、分号、环境配对、
 * 数学模式的 `$`、以及在正文里写 `\usepackage`。
 *
 * ## 名字白名单是生成的
 * 见 [TikzNames]：元件名与库名都是从仓库里实际装载的那套宏包里抽出来的。
 * 手抄的名单迟早和宏包版本脱节，而且漏一个名字就等于让工具把正确的写法报成错的。
 */
object TikzLint {

    /** 一条问题。`line` 是**源码里的行号**（从 1 起），不是块内偏移 */
    data class Finding(val line: Int, val message: String) {
        override fun toString(): String = "第 ${line} 行：$message"
    }

    /** 从 Markdown 正文里切出来的一段 TikZ 代码 */
    private class Block(val lang: String, val code: String, val startLine: Int)

    /** 免库就能用的形状（其余形状都要对应库，见 [SHAPE_LIBS]） */
    private val FREE_SHAPES = setOf("rectangle", "circle", "coordinate", "node")

    /**
     * 形状名 → 提供它的库。
     *
     * 这份表**可以手抄**，因为查的是「哪个库给了这个名字库」而非「名字存不存在」：
     * 表里没有的形状不会报错（宁可漏报也不误报），而表里有的名字一旦写了就必然需要那个库。
     * 库名本身仍由 [TikzNames.LIBRARIES] 兜底。
     */
    private val SHAPE_LIBS = mapOf(
        "rounded rectangle" to "shapes.misc",
        "cross out" to "shapes.misc",
        "chamfered rectangle" to "shapes.misc",
        "forbidden sign" to "shapes.misc",
        "diamond" to "shapes.geometric",
        "ellipse" to "shapes.geometric",
        "trapezium" to "shapes.geometric",
        "isosceles triangle" to "shapes.geometric",
        "regular polygon" to "shapes.geometric",
        "star" to "shapes.geometric",
        "cylinder" to "shapes.geometric",
        "semicircle" to "shapes.geometric",
        "kite" to "shapes.geometric",
        "dart" to "shapes.geometric",
        "single arrow" to "shapes.arrows",
        "double arrow" to "shapes.arrows",
        "arrow box" to "shapes.arrows",
        "cloud" to "shapes.symbols",
        "cloud callout" to "shapes.symbols",
        "starburst" to "shapes.symbols",
        "signal" to "shapes.symbols",
        "tape" to "shapes.symbols",
        "magnet" to "shapes.symbols",
        "rectangle split" to "shapes.multipart",
        "ellipse split" to "shapes.multipart"
    )

    /** 带参数、不带参数都触发「有没有这个命令」的名字 */
    private val UNARY_COMMANDS = setOf("\\usetikzlibrary", "\\usepgflibrary")

    /**
     * 检查一段 Markdown 正文（含 `` ```tikz `` 围栏）或一段裸 TikZ 代码。
     *
     * @return 空表示没发现问题；非空每条都写清了「哪里错、怎么改」
     */
    fun check(source: String): List<Finding> {
        val findings = ArrayList<Finding>()
        for (block in extractBlocks(source)) {
            checkBlock(block, findings)
        }
        return findings
    }

    /**
     * 把正文切成若干 TikZ 块。
     *
     * 没有围栏时整段当一个 `tikz` 块——AI 常常直接传一段 `\begin{tikzpicture}…`，
     * 要求它自己套围栏只是多一道手续。
     */
    private fun extractBlocks(source: String): List<Block> {
        val text = source.replace("\r\n", "\n")
        if (!text.contains("```")) {
            return listOf(Block("tikz", text, 1))
        }
        val out = ArrayList<Block>()
        val lines = text.split("\n")
        // 打开围栏：```语言 [选项]。这里按行判断而不是对整段做正则——
        // 拆过行以后行尾没有 `\n`，带 `\\n` 的正则一条都匹配不上，
        // 表现是「围栏里的代码全都没被检查」，很难看出来。
        val opener = Regex("^\\s*```([a-zA-Z][^`]*)$")
        var i = 0
        while (i < lines.size) {
            val open = opener.find(lines[i])
            if (open == null) {
                i++
                continue
            }
            val info = open.groupValues[1].trim()
            val lang = Regex("^([a-zA-Z]+)").find(info)?.groupValues?.get(1)?.lowercase() ?: ""
            val body = StringBuilder()
            val bodyStart = i + 2 // 1-based：围栏占一行，代码从下一行开始
            i++
            while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                if (body.isNotEmpty()) body.append('\n')
                body.append(lines[i])
                i++
            }
            if (lang in setOf("tikz", "tikzpicture", "circuitikz", "forest")) {
                out += Block(lang, body.toString(), bodyStart)
            }
            i++
        }
        return out
    }

    private fun checkBlock(block: Block, out: MutableList<Finding>) {
        val code = block.code
        if (code.isBlank()) {
            out += Finding(block.startLine, "代码块是空的")
            return
        }
        // 行号换算：块内偏移 → 正文行号
        fun at(offset: Int): Int = block.startLine + code.substring(0, offset.coerceIn(0, code.length)).count { it == '\n' }

        val stripped = stripComments(code)
        val declaredLibs = declaredLibraries(stripped)

        checkEnvironments(block, stripped, out)
        checkPackagesInBody(block, stripped, out)
        checkComponents(block, stripped, ::at, out)
        checkLibraries(block, stripped, ::at, out)
        checkShapes(block, stripped, declaredLibs, ::at, out)
        checkFeatures(block, stripped, declaredLibs, ::at, out)
        checkDollars(block, stripped, ::at, out)
        checkSemicolons(block, stripped, ::at, out)
    }

    /**
     * 去掉 `%` 注释。
     *
     * 注释掉的代码不该被检查（AI 常常留一行 `% to[A]` 作对比），但 `\%` 是正文里的百分号，
     * 不能当注释起点。
     */
    private fun stripComments(code: String): String {
        val sb = StringBuilder()
        for (line in code.split("\n")) {
            var cut = -1
            for (i in line.indices) {
                if (line[i] != '%') continue
                if (i > 0 && line[i - 1] == '\\') continue
                cut = i
                break
            }
            sb.append(if (cut >= 0) line.substring(0, cut) else line).append('\n')
        }
        return sb.toString()
    }

    /** 正文里 `\usetikzlibrary{a,b}` 与围栏方括号里声明的库，都算已声明 */
    private fun declaredLibraries(code: String): Set<String> {
        val set = HashSet<String>()
        for (m in Regex("\\\\usetikzlibrary\\s*\\{([^}]*)}").findAll(code)) {
            m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { set += it }
        }
        return set
    }

    /**
     * `\begin{X}` / `\end{X}` 配对。
     *
     * 少一个 `\end` 报的是 `! File ended while scanning use of \end`，指的行号在文件末尾，
     * 而真正漏写的地方在中间——AI 照着末尾行号找是找不着的。
     */
    private fun checkEnvironments(block: Block, code: String, out: MutableList<Finding>) {
        val stack = ArrayList<Pair<String, Int>>()
        for (m in Regex("\\\\(begin|end)\\s*\\{([^}]*)}").findAll(code)) {
            val kind = m.groupValues[1]
            val name = m.groupValues[2].trim()
            val line = block.startLine + code.substring(0, m.range.first).count { it == '\n' }
            if (kind == "begin") {
                stack += name to line
            } else {
                val idx = stack.indexOfLast { it.first == name }
                if (idx < 0) {
                    out += Finding(line, "`\\end{$name}` 找不到对应的 `\\begin{$name}`")
                } else {
                    // 中间没闭合的更内层环境，先各自报一条
                    for (i in stack.size - 1 downTo idx + 1) {
                        out += Finding(stack[i].second, "`\\begin{${stack[i].first}}` 没有闭合就遇到了 `\\end{$name}`")
                    }
                    while (stack.size > idx) stack.removeAt(stack.size - 1)
                }
            }
        }
        for (left in stack) {
            out += Finding(left.second, "`\\begin{${left.first}}` 没有对应的 `\\end{${left.first}}`")
        }
    }

    /** `\usepackage` 写在正文里必然是 `Can be used only in preamble` */
    private fun checkPackagesInBody(block: Block, code: String, out: MutableList<Finding>) {
        for (m in Regex("\\\\usepackage\\s*(\\[[^\\]]*])?\\s*\\{([^}]*)}").findAll(code)) {
            val line = block.startLine + code.substring(0, m.range.first).count { it == '\n' }
            val pkg = m.groupValues[2].trim()
            out += Finding(
                line,
                "`\\usepackage{$pkg}` 不能在正文里写（TeX 只允许在导言区），会报 " +
                    "`Can be used only in preamble`。需要的库改成 `\\usetikzlibrary{...}`，" +
                    "宏包改成在代码块的语言标记后加方括号，例如 ```tikz [pgfplots]"
            )
        }
    }

    /**
     * `to[...]` 里的元件名。
     *
     * 这是出错率最高的一条：`to[A]`（电流表）、`to[s]`（开关）看着都很合理，
     * circuitikz 里却没有。**单字母别名只有 R、C、L、V、I、D。**
     */
    private fun checkComponents(
        block: Block,
        code: String,
        at: (Int) -> Int,
        out: MutableList<Finding>
    ) {
        if (block.lang != "circuitikz" && !code.contains("\\begin{circuitikz}")) return
        for (m in Regex("\\bto\\s*\\[([^\\]]*)]").findAll(code)) {
            val inner = m.groupValues[1]
            val head = inner.split(',').firstOrNull()?.trim().orEmpty()
            if (head.isEmpty()) continue
            // 只查**裸名字**。`to[out=45,in=180]` 是 TikZ 自己的路径键而不是元件，
            // 带 `=` 的一律放过 —— 误报比漏报更糟：AI 会跑去改一个本来没错的地方。
            if (head.contains('=')) continue
            val name = head
            if (name.isEmpty()) continue
            if (name in TikzNames.COMPONENTS) continue
            // 名字里带反斜杠或花括号的是宏展开后才会出现的写法，静态判断不了，放过
            if (name.any { it == '\\' || it == '{' || it == '}' }) continue
            out += Finding(at(m.range.first), unknownComponent(name))
        }
    }

    private fun unknownComponent(name: String): String {
        val guess = when (name.lowercase()) {
            "a", "am" -> "ammeter"
            "v", "vm" -> "voltmeter"
            "s", "sw", "k" -> "normal open switch"
            "r" -> "R"
            "c", "cap" -> "C"
            "l" -> "L"
            "b", "batt", "e" -> "battery1"
            "d" -> "empty diode"
            "pot", "vr", "rh" -> "potentiometer"
            "gnd", "earth" -> "ground"
            "lamp", "bulb" -> "lamp"
            else -> null
        }
        val hint = if (guess != null) "是想写 `$guess` 吗？" else
            "用 knowledge_check_tikz 之外的办法确认名字——`to[...]` 只认元件名，不能写宏或标签"
        return "`to[$name]` 里的 `$name` 不是元件名，会报 `I do not know the key '/tikz/$name'`。$hint" +
            "（单字母别名只有 R、C、L、V、I、D；电流表是 `ammeter`，开关是 `normal open switch` / `normal closed switch`）"
    }

    /** `\usetikzlibrary{...}` 里的库名 */
    private fun checkLibraries(
        block: Block,
        code: String,
        at: (Int) -> Int,
        out: MutableList<Finding>
    ) {
        for (m in Regex("\\\\usetikzlibrary\\s*\\{([^}]*)}").findAll(code)) {
            for (name in m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
                if (name in TikzNames.LIBRARIES) continue
                if (name.any { it == '\\' || it == '{' || it == '}' }) continue
                out += Finding(
                    at(m.range.first),
                    "没有叫 `$name` 的 TikZ 库，会报 `I did not find the tikz library '$name'`。" +
                        "注意 pgfplots / circuitikz / forest 是**宏包**不是库，" +
                        "要写在代码块的方括号里（```tikz [pgfplots]），不能 `\\usetikzlibrary{pgfplots}`"
                )
            }
        }
    }

    /**
     * 形状要不要声明库。
     *
     * `rounded rectangle`、`diamond`、`cloud` 这些看着像内置的一样，实际都靠
     * `shapes.*` 系列库提供。漏声明报的是 `I do not know the key '/tikz/rounded rectangle'`，
     * 和「名字拼错」长得一模一样，AI 很容易去改名字。
     */
    private fun checkShapes(
        block: Block,
        code: String,
        declared: Set<String>,
        at: (Int) -> Int,
        out: MutableList<Finding>
    ) {
        for (m in Regex("\\\\node\\s*\\[([^\\]]*)]").findAll(code)) {
            val opts = m.groupValues[1].split(',').map { it.trim() }
            for (opt in opts) {
                if (opt.isEmpty()) continue
                val name = opt.substringBefore('=').trim()
                if (name in FREE_SHAPES) continue
                val lib = SHAPE_LIBS[name] ?: continue
                if (lib in declared) continue
                out += Finding(
                    at(m.range.first),
                    "形状 `$name` 由 `$lib` 库提供，没声明就报 `I do not know the key '/tikz/$name'`。" +
                        "在这个代码块的语言标记后加方括号：```tikz [$lib]，" +
                        "或在正文里写 `\\usetikzlibrary{$lib}`"
                )
            }
        }
    }

    /** 需要库才成立的功能：坐标计算、相对定位、装饰、fit */
    private fun checkFeatures(
        block: Block,
        code: String,
        declared: Set<String>,
        at: (Int) -> Int,
        out: MutableList<Finding>
    ) {
        fun need(lib: String, offset: Int, what: String, error: String) {
            if (lib in declared) return
            out += Finding(at(offset), "$what 需要 `$lib` 库，没声明会报 `$error`。加 ```${block.lang} [$lib] 或 `\\usetikzlibrary{$lib}`")
        }

        Regex("\\$\\s*\\(").findAll(code).firstOrNull()?.let {
            need("calc", it.range.first, "`\\$( … )` 坐标计算", "You need to say \\usetikzlibrary{calc} for coordinate calculation")
        }
        Regex("\\$\\s*\\(\\s*[A-Za-z][\\w-]*\\s*!").findAll(code).firstOrNull()?.let {
            need("calc", it.range.first, "坐标插值 `!(比例)!(目标)`", "You need to say \\usetikzlibrary{calc} for coordinate calculation")
        }
        Regex("\\b(above|below|left|right|above left|above right|below left|below right)\\s*=\\s*[^{\\n]*?\\bof\\b")
            .findAll(code).firstOrNull()?.let {
                need("positioning", it.range.first, "`below=… of` 这类相对定位", "Unknown operator `o' or `of'")
            }
        Regex("\\\\node\\s*\\[[^\\]]*\\bfit\\s*=").findAll(code).firstOrNull()?.let {
            need("fit", it.range.first, "`fit=` 包住若干节点", "I do not know the key '/tikz/fit'")
        }
        Regex("\\bdecoration\\s*=").findAll(code).firstOrNull()?.let {
            need("decorations.pathmorphing", it.range.first, "`decoration=` 装饰", "You need to load a decoration library")
        }
        Regex("\\bdecorate\\b").findAll(code).firstOrNull()?.let {
            need("decorations.pathmorphing", it.range.first, "`decorate` 装饰", "You need to load a decoration library")
        }
    }

    /**
     * 数学模式的 `$` 配对。
     *
     * TikZ 里 `$x^2$` 是行内公式，漏一个会报 `! Extra }, or forgotten $`，
     * 但报的位置在环境末尾，不是漏写的那一行。
     */
    private fun checkDollars(block: Block, code: String, at: (Int) -> Int, out: MutableList<Finding>) {
        var i = 0
        var open = -1
        while (i < code.length) {
            val c = code[i]
            if (c == '\\' && i + 1 < code.length) {
                i += 2
                continue
            }
            if (c == '$') {
                // `$$…$$` 是行间公式，整对跳过
                if (i + 1 < code.length && code[i + 1] == '$') {
                    i += 2
                    continue
                }
                if (open < 0) open = i else open = -1
            }
            i++
        }
        if (open >= 0) {
            out += Finding(
                at(open),
                "这个 `${'$'}` 没有配对的 `${'$'}`（数学模式没闭合），TeX 会在块尾报 " +
                    "`! Extra }, or forgotten ${'$'}`。每个 `${'$'}…${'$'}` 要成对，公式里不要单独写 `${'$'}`"
            )
        }
    }

    /**
     * 语句结尾的分号。
     *
     * `\draw (0,0) -- (1,0)` 少一个 `;` 报的是 `Giving up on this path. Did you forget a semicolon?`。
     * 多行路径是合法的，所以这里只查「到块尾还没遇到分号」的语句。
     */
    private fun checkSemicolons(block: Block, code: String, at: (Int) -> Int, out: MutableList<Finding>) {
        val starters = Regex(
            "^(\\s*)(\\\\draw|\\\\path|\\\\node|\\\\fill|\\\\filldraw|\\\\shade|\\\\shadedraw|\\\\clip|\\\\coordinate|\\\\matrix|\\\\foreach)\\b",
            RegexOption.MULTILINE
        )
        val starts = ArrayList<Int>()
        for (m in starters.findAll(code)) {
            // \foreach 是循环语句，本身也要分号，但它后面常常紧跟别的语句，一起算即可
            starts += m.range.first + m.groupValues[1].length
        }
        if (starts.isEmpty()) return
        // 从每个语句起点往后找第一个分号（不跨语句起点）；找不到就是没写
        for ((idx, start) in starts.withIndex()) {
            val next = if (idx + 1 < starts.size) starts[idx + 1] else code.length
            val seg = code.substring(start, next)
            if (seg.contains(';')) continue
            // 下一条语句本身就说明上一条结束了——那种情况多半是故意省了分号也不算错，
            // 但 TeX 恰好在这一点上是严格的，仍然报出来
            val keyword = seg.takeWhile { !it.isWhitespace() }
            out += Finding(
                at(start),
                "`$keyword` 这一句到代码块结尾都没有分号，会报 `Giving up on this path. Did you forget a semicolon?`"
            )
        }
    }
}
