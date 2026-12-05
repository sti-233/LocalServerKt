package localserver.module

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/**
 * [TikzLint] 的回归。
 *
 * 每条用例都对着一个**实测过的 TeX 报错**写的（见各用例注释里的错误原文），
 * 所以这里的断言不只是"我的正则匹配上了"，而是"这条规则确实对应一种真实的编译失败"。
 * 同时专门留了几条**不该报**的：误报会让模型去改本来正确的代码，比漏报更糟。
 */
class TikzLintTest {

    private fun messages(src: String) = TikzLint.check(src).map { it.message }

    // ===== 元件名 =====

    @Test
    fun `to A is not a component`() {
        // ! Package pgfkeys Error: I do not know the key '/tikz/A'
        val msgs = messages(
            """
            ```circuitikz
            \begin{circuitikz}
            \draw (0,0) to[A] (2,0);
            \end{circuitikz}
            ```
            """.trimIndent()
        )
        assertEquals(1, msgs.size, msgs.toString())
        assertTrue(msgs[0].contains("`to[A]`"), msgs[0])
        assertTrue(msgs[0].contains("ammeter"), "应该建议用 ammeter 而不是只说名字不对：${msgs[0]}")
    }

    @Test
    fun `known components pass`() {
        val msgs = messages(
            """
            ```circuitikz
            \begin{circuitikz}[european]
            \draw (0,0) to[battery1, l=${'$'}E${'$'}] (0,2) to[ammeter] (2,2) to[R, l=${'$'}R${'$'}] (4,2)
                  to[normal open switch, l=${'$'}S${'$'}] (4,0) to[short] (0,0);
            \end{circuitikz}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    @Test
    fun `path modifiers inside to are not component names`() {
        // to[out=45,in=180] 是 TikZ 的路径键，不属于 circuitikz 的元件表
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \draw (0,0) to[out=45,in=180] (2,1);
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    // ===== 库 =====

    @Test
    fun `unknown library is reported`() {
        // ! Package tikz Error: I did not find the tikz library 'nosuchlib'.
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \usetikzlibrary{nosuchlib}
            \draw (0,0) -- (1,0);
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("nosuchlib") }, msgs.toString())
    }

    @Test
    fun `pgfplots as a library is reported`() {
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \usetikzlibrary{pgfplots}
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("宏包") }, msgs.toString())
    }

    @Test
    fun `unknown library in fence options is not our business`() {
        // 方括号里的是前端 tikzBlockHtml 的事，静态检查只看正文
        val msgs = messages(
            """
            ```tikz [positioning,calc]
            \begin{tikzpicture}
            \draw (0,0) -- (1,0);
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    // ===== 需要库的功能 =====

    @Test
    fun `calc without declaration is reported`() {
        // ! Package tikz Error: You need to say \usetikzlibrary{calc} for coordinate calculation.
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \coordinate (A) at (0,0);
            \coordinate (B) at (2,2);
            \draw (A) -- (${'$'}(A)!.6!(B)${'$'});
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("calc") }, msgs.toString())
    }

    @Test
    fun `calc declared in body passes`() {
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \usetikzlibrary{calc}
            \coordinate (A) at (0,0);
            \draw (A) -- (${'$'}(A)!.5!(2,2)${'$'});
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    @Test
    fun `positioning without declaration is reported`() {
        // ! Package PGF Math Error: Unknown operator `o' or `of' (in '1cm of a').
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \node (a) at (0,0) {A};
            \node[below=1cm of a] {B};
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("positioning") }, msgs.toString())
    }

    @Test
    fun `decoration without declaration is reported`() {
        // ! Package tikz Error: You need to load a decoration library.
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \draw[decorate, decoration={snake}] (0,0) -- (2,0);
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("decorations") }, msgs.toString())
    }

    // ===== 形状 =====

    @Test
    fun `rounded rectangle needs shapes misc`() {
        // ! Package pgfkeys Error: I do not know the key '/tikz/rounded rectangle'
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \node[rounded rectangle, draw] at (0,0) {a};
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("shapes.misc") }, msgs.toString())
    }

    @Test
    fun `rounded corners is not a shape`() {
        // `rounded corners=3pt` 是画线选项，不是形状，不该被当成缺库
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \node[draw, thick, rounded corners=3pt] at (0,0) {a};
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    @Test
    fun `shape with library declared passes`() {
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \usetikzlibrary{shapes.geometric}
            \node[diamond, draw] at (0,0) {a};
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    // ===== 分号 / 环境 / $ =====

    @Test
    fun `missing semicolon is reported`() {
        // ! Package tikz Error: Giving up on this path. Did you forget a semicolon?.
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \draw (0,0) -- (1,0)
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("分号") }, msgs.toString())
    }

    @Test
    fun `multi line path with trailing semicolon passes`() {
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \draw (0,0) -- (1,0)
                         -- (1,1)
                         -- cycle;
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    @Test
    fun `unclosed environment is reported`() {
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \draw (0,0) -- (1,0);
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("没有对应的") }, msgs.toString())
    }

    @Test
    fun `stray end is reported`() {
        val msgs = messages(
            """
            ```tikz
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("找不到对应") }, msgs.toString())
    }

    @Test
    fun `unbalanced dollar is reported`() {
        // ! Extra }, or forgotten $
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \node at (0,0) {${'$'}x^2};
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("数学模式") }, msgs.toString())
    }

    @Test
    fun `escaped dollar is not counted`() {
        // `\$` 是字面量美元符（\node at (0,0) {价格 \$5};），不能被当成数学模式的开头
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \node at (0,0) {价格 \${'$'}5};
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    // ===== 正文里写 \usepackage =====

    @Test
    fun `usepackage in body is reported`() {
        // ! LaTeX Error: Can be used only in preamble.
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \usepackage{circuitikz}
            \draw (0,0) -- (1,0);
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("导言区") }, msgs.toString())
    }

    // ===== 不误报 =====

    @Test
    fun `chinese inside node text passes`() {
        // 页面的占位符遮罩会处理中文，静态检查不该把它算成错
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            \node[draw] at (0,0) {导数};
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    @Test
    fun `commented code is skipped`() {
        val msgs = messages(
            """
            ```tikz
            \begin{tikzpicture}
            % \draw (0,0) to[A] (2,0);
            \draw (0,0) -- (1,0);
            \end{tikzpicture}
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    @Test
    fun `bare code without fences is checked`() {
        // AI 常直接传一段 \begin{tikzpicture}，不套围栏
        val msgs = messages(
            """
            \begin{tikzpicture}
            \node[cloud, draw] at (0,0) {a};
            \end{tikzpicture}
            """.trimIndent()
        )
        assertTrue(msgs.any { it.contains("shapes.symbols") }, msgs.toString())
    }

    @Test
    fun `non tikz code fence is ignored`() {
        val msgs = messages(
            """
            ```javascript
            to[A]  // 这不是 TikZ
            ```
            """.trimIndent()
        )
        assertTrue(msgs.isEmpty(), msgs.toString())
    }

    @Test
    fun `line numbers point at the offending line`() {
        val src = """
            # 标题

            正文一段。

            ```tikz
            \begin{tikzpicture}
            \draw (0,0) -- (1,0);
            \node[rounded rectangle] at (0,1) {a};
            \end{tikzpicture}
            ```
        """.trimIndent()
        val findings = TikzLint.check(src)
        assertEquals(1, findings.size, findings.toString())
        // 围栏在正文第 5 行，代码块第一行是第 6 行，出问题的 node 在块内第 3 行 → 正文第 8 行
        assertEquals(8, findings[0].line)
    }
}
