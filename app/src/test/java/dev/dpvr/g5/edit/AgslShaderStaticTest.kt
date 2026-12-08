package dev.dpvr.g5.edit

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AGSL シェーダの静的検査（再発防止・review v1.2 §1.1）。
 *
 * 実機 GPU では AGSL のコンパイル失敗が即クラッシュになる（`LiveLowLightShader` の `flat` 予約語で
 * 実際にクラッシュループした）。`app/src/main/java` のソースから AGSL 文字列を自動収集し、
 * 実機に出る前に JVM で以下を機械検証する:
 *
 *  1. GLSL ES 3.00 / SkSL / AGSL の予約語を識別子（uniform・変数・関数・引数）に使っていない
 *  2. `pow(` の第 1 引数が 0 を取り得ない（`max(..., 正の下限)` でガードされている）
 *  3. `uniform` 宣言名と Kotlin 側の `setFloatUniform` / `setIntUniform` /
 *     `createRuntimeShaderEffect` の文字列リテラルが 1 対 1 で一致する
 */
class AgslShaderStaticTest {

    // ---------------------------------------------------------------- 予約語

    private companion object {
        /** GLSL ES 3.00 / SkSL / AGSL の予約語（識別子に使うとコンパイル失敗 or 実機クラッシュ）。 */
        val RESERVED = setOf(
            // AGSL / SkSL の修飾子・予約済みキーワード
            "flat", "smooth", "noperspective", "centroid", "patch", "sample", "filter",
            "input", "output", "active", "common", "partition", "asm", "class", "union",
            "enum", "typedef", "template", "this", "goto", "inline", "noinline", "volatile",
            "public", "static", "extern", "external", "interface", "long", "short", "double",
            "fixed", "unsigned", "superp",
            // 予約型
            "hvec2", "hvec3", "hvec4", "fvec2", "fvec3", "fvec4",
            "half", "half2", "half3", "half4", "float2x2", "float3x3", "float4x4",
            "dvec2", "dvec3", "dvec4", "sampler1D", "sampler2D", "sampler3D", "samplerCube",
        )

        /** 宣言の型として現れるトークン。 */
        const val TYPE = "(?:float|half|int|bool|void|float2|float3|float4|half2|half3|half4|float2x2|float3x3|float4x4|shader)"

        val UNIFORM = Regex("""uniform\s+$TYPE\s+(\w+)\s*;""")
        val FUNCTION_DEF = Regex("""(?:half4|half3|float3|float2|float|void|bool|int)\s+(\w+)\s*\(""")
        val DECLARATION = Regex("""(?:float2|float3|float4|float|int|half4|half3|half2|bool|shader)\s+(\w+)\s*(?:=|;|,|\))""")
        val TRIPLE_QUOTED = Regex("\"\"\"([\\s\\S]*?)\"\"\"")
    }

    private fun sources(): List<File> {
        val root = listOf(File("src/main/java"), File("app/src/main/java"))
            .firstOrNull { it.isDirectory }
            ?: error("app/src/main/java not found (cwd=${File(".").absolutePath})")
        return root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .sortedBy { it.path }
            .toList()
    }

    /** ファイル内の AGSL 文字列（`half4 main(` を含む三重引用符リテラル）。 */
    private fun shadersIn(file: File): List<String> =
        TRIPLE_QUOTED.findAll(file.readText()).map { it.groupValues[1] }
            .filter { it.contains("half4 main(") }
            .toList()

    private fun stringLiterals(file: File, function: String): Set<String> {
        val text = file.readText()
        val regex = Regex("""\b$function\s*\(\s*"([^"]+)"""")
        return regex.findAll(text).map { it.groupValues[1] }.toSet()
    }

    /** ファイル内の `createRuntimeShaderEffect(<式>, 入力名)` の入力 uniform 名（定数は定義値へ解決）。 */
    private fun contentUniforms(file: File): Set<String> {
        val text = file.readText()
        val constants = Regex("""const val (\w+)\s*=\s*"([^"]+)"""")
            .findAll(text)
            .associate { it.groupValues[1] to it.groupValues[2] }
        val regex = Regex("""createRuntimeShaderEffect\s*\([\s\S]*?,\s*(\w+|"[^"]+")\s*\)""")
        return regex.findAll(text).mapNotNull { match ->
            val token = match.groupValues[1]
            if (token.startsWith("\"")) token.trim('"') else (constants[token] ?: token)
        }.toSet()
    }

    @Test
    fun allAgslShadersPassStaticChecks() {
        var shaderCount = 0
        for (file in sources()) {
            val shaders = shadersIn(file)
            if (shaders.isEmpty()) continue
            val setNames = stringLiterals(file, "setFloatUniform") + stringLiterals(file, "setIntUniform")
            val declaredInFile = shaders.flatMap { UNIFORM.findAll(it).map { m -> m.groupValues[1] }.toList() }.toSet()
            val content = contentUniforms(file)
            for (shader in shaders) {
                shaderCount++
                val violations = violations(shader, declaredInFile, setNames + content)
                assertTrue("${file.path}: ${violations.joinToString("; ")}", violations.isEmpty())
            }
        }
        assertTrue("AGSL 文字列が見つからない（検査が空振りしている）", shaderCount >= 3)
    }

    @Test
    fun checkerRejectsKnownBadShader() {
        val bad = """
            uniform shader content;
            uniform float2 flat;
            half4 main(float2 coord) {
                float3 rgb = pow(float3(content.eval(coord).rgb), float3(0.68));
                return half4(half3(rgb), 1.0);
            }
        """.trimIndent()
        val violations = violations(bad, setOf("content"), setOf("content", "flat"))
        assertTrue("reserved word", violations.any { it.contains("予約語") && it.contains("flat") })
        assertTrue("pow guard", violations.any { it.contains("pow") })
    }

    // ---------------------------------------------------------------- checker

    private fun violations(shader: String, declaredInFile: Set<String>, setNames: Set<String>): List<String> {
        val out = ArrayList<String>()

        // 1. 予約語
        val identifiers = ArrayList<String>()
        UNIFORM.findAll(shader).forEach { identifiers += it.groupValues[1] }
        // 関数定義の名前（`main` は許可）
        FUNCTION_DEF.findAll(shader).forEach { if (it.groupValues[1] != "main") identifiers += it.groupValues[1] }
        DECLARATION.findAll(shader).forEach { identifiers += it.groupValues[1] }
        for (name in identifiers.distinct()) {
            if (name in RESERVED) out += "予約語 '$name' を識別子に使っている"
        }

        // 2. pow の第 1 引数ガード（max(...) で 0 より大きい下限を与えていること）
        var index = shader.indexOf("pow(")
        while (index >= 0) {
            val args = firstArgument(shader, index + 3)
            val guarded = args.contains("max(") && hasPositiveLiteral(args)
            if (!guarded) out += "pow の第 1 引数が 0 を取り得る（max(..., 正の下限) が無い）: ${args.take(40)}"
            index = shader.indexOf("pow(", index + 1)
        }

        // 3. uniform と Kotlin 側 setter の 1 対 1 一致
        val declared = UNIFORM.findAll(shader).map { it.groupValues[1] }.toSet()
        for (name in declared) {
            if (name !in setNames) out += "uniform '$name' を設定する setter / createRuntimeShaderEffect が無い"
        }
        for (name in setNames) {
            if (name !in declaredInFile) out += "setter '$name' に対応する uniform 宣言が無い"
        }
        return out
    }

    /** `(` の次から対応する `)` の直前までの第 1 引数。 */
    private fun firstArgument(shader: String, open: Int): String {
        var depth = 0
        var i = open
        while (i < shader.length) {
            when (shader[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return shader.substring(open + 1, i)
                }
                ',' -> if (depth == 1) return shader.substring(open + 1, i)
            }
            i++
        }
        return shader.substring(open + 1)
    }

    private val NUMBER = Regex("""(?:\d+\.\d*|\.\d+|\d+)(?:[eE][-+]?\d+)?""")

    /** 文字列中の数値リテラルに 0 より大きいものが含まれるか。 */
    private fun hasPositiveLiteral(text: String): Boolean =
        NUMBER.findAll(text).any { (it.value.toDoubleOrNull() ?: 0.0) > 0.0 }

    @Test
    fun reservedWordListCoversReportedCrash() {
        // 実機クラッシュの原因語が一覧から抜けたら検知する
        assertEquals(true, "flat" in RESERVED)
        assertTrue("smooth" in RESERVED && "centroid" in RESERVED && "filter" in RESERVED)
    }
}
