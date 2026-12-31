// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.google.gson.JsonParser
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.util.io.FileUtil
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.editor.BloodVocabulary
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Opt-in comparison with an official Blood release; `scripts/check-blood-release.sh` runs it.
 * Each test does nothing when a variable it needs is unset.
 *
 * - `BLOOD_COMPILER` names the `blood` executable of the release.
 * - `BLOOD_CORPUS` names a checkout of the Blood repository at the same release.
 * - `BLOOD_AGREEMENT_REPORT` optionally names a file for the full list of disagreements.
 */
class BloodCompilerAgreementTest : BloodLightTestCase() {

    private val compiler = System.getenv("BLOOD_COMPILER")?.let(::File)
    private val corpus = System.getenv("BLOOD_CORPUS")?.let(::File)

    fun testCompilerAgreesWithGrammarSamples() {
        assertCompilerAgrees(BloodParserGrammarTest.ACCEPTED, BloodParserGrammarTest.REFUSED, "fn")
    }

    /** The compiler looks at these only when every file of the package parses, so they are checked apart from the others. */
    fun testCompilerAgreesWithDeclarationSamples() {
        fun apart(samples: List<String>, prefix: String) =
            samples.mapIndexed { index, sample -> "namespace p.$prefix$index\n${sample.trimIndent()}" }
        assertCompilerAgrees(
            apart(BloodParserGrammarTest.ACCEPTED_DECLARATIONS, "accepted"),
            apart(BloodParserGrammarTest.REFUSED_DECLARATIONS, "refused"),
            "namespace p.last\nstruct P {}\ntrait T {}\npub impl T for P {}",
        )
    }

    private fun assertCompilerAgrees(acceptedSamples: List<String>, refusedSamples: List<String>, broken: String) {
        val compiler = compiler ?: return
        val accepted = acceptedSamples.map { it.trimIndent() }
        val refused = refusedSamples.map { it.trimIndent() }
        val errors = compilerSyntaxErrors(compiler, accepted + refused, broken)
        val wrong = accepted.indices.filter { it in errors }.map { "refused: ${errors[it]}\n${accepted[it]}" } +
            refused.indices.filter { it + accepted.size !in errors }.map { "accepted:\n${refused[it]}" }
        assertTrue("The compiler disagrees with BloodParserGrammarTest:\n${wrong.joinToString("\n\n")}", wrong.isEmpty())
    }

    /** Feeds the sources quoted in the parser tests of the Blood repository to the compiler and to the plugin. */
    fun testPluginAgreesWithCompilerOnBloodParserTests() {
        val compiler = compiler ?: return
        val corpus = corpus ?: return
        val samples = quotedSamples(corpus.resolve("compiler/syntax"))
        assertTrue("Only ${samples.size} samples found; did Blood rename its test helpers?", samples.size >= MIN_SAMPLES)
        val errors = compilerSyntaxErrors(compiler, samples)
        val known = knownDisagreements()
        val found = LinkedHashMap<String, String>()
        for ((index, sample) in samples.withIndex()) {
            val mine = pluginError(sample)
            val theirs = errors[index]
            if ((mine == null) == (theirs == null)) continue
            val key = sample.replace("\\", "\\\\").replace("\n", "\\n")
            found[key] = if (mine == null) "MISSED  $theirs" else "FALSE   $mine"
        }
        System.getenv("BLOOD_AGREEMENT_REPORT")?.let { report ->
            val lines = found.map { (key, why) -> "${if (key in known) "known " else "NEW   "}$why :: $key" }
            File(report).writeText(
                (listOf("samples=${samples.size} refused=${errors.size} disagreements=${found.size}") + lines)
                    .joinToString("\n", postfix = "\n"),
            )
        }
        val new = found.filterKeys { it !in known }
        assertTrue("New disagreements:\n${new.entries.joinToString("\n") { "${it.value} :: ${it.key}" }}", new.isEmpty())
        val stale = known - found.keys
        assertTrue("Remove from $KNOWN_FILE, no longer a disagreement:\n${stale.joinToString("\n")}", stale.isEmpty())
    }

    fun testVocabularyMatchesRelease() {
        val corpus = corpus ?: return
        val kinds = corpus.resolve("compiler/syntax/parse/token/kinds.blood").readText()
        fun words(enum: String): Set<String> {
            val body = kinds.substringAfter("enum $enum {", "").substringBefore("\n}")
            return Regex("""spell: "([^"]+)"""").findAll(body).map { it.groupValues[1].replace("$$", "$") }.toSet()
        }
        assertEquals("Reserved words", words("Keyword").sorted(), BloodTypes.HARD_KEYWORDS.sorted())
        assertEquals("Contextual words", words("ContextWord").sorted(), BloodTypes.CONTEXTUAL_WORDS.sorted())
        assertEquals("Type heads", words("TypeHead").sorted(), BloodTypes.TYPE_HEAD_WORDS.sorted())
        assertEquals("Expression heads", words("ExprHead").sorted(), EXPRESSION_HEADS.sorted())
        assertEquals("Punctuation", words("Punct").sorted(), PUNCTUATION.sorted())

        // `@prelude`, perhaps more attributes and doc comments, then the declaration.
        val item = Regex("""@prelude\b[^\n]*?(?:\n\s*(?:@|//)[^\n]*)*\s+(?:(?:pub|linear|shareable)\s+)*(?:struct|enum|trait|type)\s+(?:std\.)?(\w+)""")
        val prelude = corpus.resolve("std").walkTopDown()
            .filter { it.isFile && it.extension == "blood" && !it.name.endsWith("_tests.blood") }
            .flatMap { file -> item.findAll(file.readText()).map { it.groupValues[1] } }
            .toSet()
        assertTrue("Only $prelude found in the prelude", prelude.size >= 15)
        val offered = BloodVocabulary.BUILTIN_TYPES.toSet() - BloodVocabulary.SCALAR_TYPES.toSet()
        assertEquals("Prelude types and traits", prelude.sorted(), offered.sorted())
    }

    private fun pluginError(code: String): String? {
        val file = configure(code)
        PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java)?.let { return it.errorDescription }
        // Of the annotators' errors only those about escapes are the parser's business.
        if ('\\' !in code) return null
        return myFixture.doHighlighting(HighlightSeverity.ERROR).firstOrNull { it.text.startsWith("\\") }?.description
    }

    /** The compiler's first syntax error for each of [sources] it refuses, by index. It must refuse [broken] too. */
    private fun compilerSyntaxErrors(compiler: File, sources: List<String>, broken: String = "fn"): Map<Int, String> {
        val dir = FileUtil.createTempDirectory("blood-agreement", null)
        try {
            val project = dir.resolve("p").apply { mkdirs() }
            project.resolve("package.blood").writeText("Package { name: \"p\" }\n")
            // One file the compiler must refuse: without its error the output was not understood.
            for ((index, source) in (sources + broken).withIndex()) project.resolve("s$index.blood").writeText(source)
            val output = dir.resolve("out.json")
            val process = ProcessBuilder(compiler.path, "--json", "--all-errors", "check", ".")
                .directory(project)
                .redirectOutput(output)
                .redirectError(dir.resolve("err.txt"))
                .apply { environment()["HOME"] = dir.path }
                .start()
            if (!process.waitFor(5, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                fail("The Blood compiler did not finish")
            }
            val json = output.readLines().lastOrNull { it.startsWith("{") }
                ?: error("No JSON from the compiler: ${dir.resolve("err.txt").readText().take(2_000)}")
            val site = Regex("""rejected (?:$PARSER_CODES): (.*?)(?: \(s\d+\.blood\))? at s(\d+)\.blood:\d+:\d+""", RegexOption.DOT_MATCHES_ALL)
            val errors = LinkedHashMap<Int, String>()
            for (diagnostic in JsonParser.parseString(json).asJsonObject.getAsJsonArray("diagnostics")) {
                val match = site.find(diagnostic.asString) ?: continue
                errors.putIfAbsent(match.groupValues[2].toInt(), match.groupValues[1].replace("\n", " ").take(160))
            }
            assertNotNull("The compiler's output was not understood: ${json.take(2_000)}", errors.remove(sources.size))
            return errors
        } finally {
            FileUtil.delete(dir)
        }
    }

    private fun quotedSamples(dir: File): List<String> {
        val calls = Regex("""\b(${HELPERS.keys.joinToString("|")})\("((?:[^"\\]|\\.)*)"""")
        return dir.listFiles { file -> file.name.endsWith("_tests.blood") }.orEmpty().sortedBy { it.name }
            .flatMap { file -> calls.findAll(file.readText()).toList() }
            .mapNotNull { call -> unquote(call.groupValues[2])?.let { HELPERS.getValue(call.groupValues[1])(it) } }
            .filter { it.isNotBlank() }
            .distinct()
    }

    /** The value of an ordinary Blood string literal, or null when it has interpolation holes. */
    private fun unquote(literal: String): String? {
        val out = StringBuilder()
        var i = 0
        while (i < literal.length) {
            val c = literal[i++]
            if (c == '$') {
                if (literal.getOrNull(i) != '$') return null
                i++
                out.append('$')
            } else if (c != '\\') {
                out.append(c)
            } else when (val escape = literal[i++]) {
                'n' -> out.append('\n')
                't' -> out.append('\t')
                'r' -> out.append('\r')
                '\\', '"', '\'' -> out.append(escape)
                else -> return null
            }
        }
        return out.toString()
    }

    private fun knownDisagreements(): Set<String> =
        File(KNOWN_FILE).readLines().filter { it.isNotBlank() && !it.startsWith("#") }.toSet()

    private companion object {
        const val KNOWN_FILE = "src/test/resources/blood-known-disagreements.txt"
        const val MIN_SAMPLES = 400

        /** Error codes the compiler's lexer and parser use; `Code.` in `compiler/syntax/parse*`. */
        const val PARSER_CODES = "syntax_error|old_syntax|unclosed_delimiter|unterminated_string"

        val WHOLE_FILE = { source: String -> source }
        val EXPRESSION = { source: String -> "fn f() {\n$source\n}" }
        val TYPE = { source: String -> "fn f(x: $source) {}" }
        val PATTERN = { source: String -> "fn f() { match x { $source => 1 } }" }

        /** Helpers of Blood's parser tests that take a source, and how the source becomes a file. */
        val HELPERS: Map<String, (String) -> String> = mapOf(
            "item_fixture" to WHOLE_FILE, "item_accepted" to WHOLE_FILE, "item_refused" to WHOLE_FILE,
            "parse_refused_saying" to WHOLE_FILE, "pc_refuses" to WHOLE_FILE, "parse" to WHOLE_FILE,
            "expr_fixture" to EXPRESSION, "expr_accepts" to EXPRESSION, "expr_reject_at" to EXPRESSION,
            "expr_refusal" to EXPRESSION,
            "type_fixture" to TYPE, "type_refusal" to TYPE,
            "pat_fixture" to PATTERN, "pat_refusal" to PATTERN,
        )

        /** Expression heads and punctuation the plugin supports. A new one needs support in the lexer and parser. */
        val EXPRESSION_HEADS = setOf(
            "assert", "fail", "try", "provide", "scope", "fork", "all", "race", "quote", "race_ok", "with_timeout",
        )
        val PUNCTUATION = setOf(
            "@", "$", "?", "(", ")", "{", "}", "[", "]", ",", ";", ":", ".", "=", "<", ">", "+", "-", "*", "/", "%",
            "&", "|", "^", "!", "~", "..", "...", "->", "=>", "==", "!=", "<=", ">=", "<<", ">>", "&&", "||", "??",
        )
    }
}
