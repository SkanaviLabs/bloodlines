# Blood Language Support for IntelliJ IDEA

Native IntelliJ IDEA support for the [Blood](https://blood-lang.org/) programming language:
`.blood` source files, including `package.blood` and `workspace.blood` manifests.

The plugin is self-contained. It does **not** need the `blood` compiler, a toolchain install, or a
language server to provide its editor features; it is a lightweight, tolerant lexer/parser built on the
IntelliJ Platform.

## Features

- **Syntax highlighting** for hard reserved keywords, contextual keywords in their keyword positions
  (`pub`, `is`, `in`, `needs`, `trait`, `impl`, `service`, `assert`, `try`, …), attributes and attribute
  names, doc and line comments, numbers, characters, ordinary/interpolated/raw/block/byte/C strings
  (including literal newlines in ordinary/byte/C strings), the `$` splice token, `@#hex` pins, ellipsis
  (`...`), tuple numeric member indexes (`pair.0`), raw identifiers (`r#type`), operators and brackets.
  A **Settings | Editor | Color Scheme | Blood** page previews all colours (see
  `examples/color-preview.blood`).
- **Go to declaration** (native PSI references, no external index):
  - top-level declarations: functions, structs, enums, constants, type aliases, traits, services, layers,
    bundles;
  - function parameters, type parameters, `let` / `for` / `loop` binders, match / catch / closure pattern
    binders and `if` / `while … is` binders;
  - lexical scoping with nested block shadowing, the `let x = x + 1` right-hand-side rule, and
    companion names (`Line.total`, `Greeter.Plain`);
  - qualified names (`Enum.Variant`, `Type.op`, `namespace.Type`, owner-qualified companions such as
    `shop.Line.total`) and cross-file resolution inside the same namespace.
- **Find Usages** and **Rename** refactoring for ordinary free functions, top-level declarations and local
  binders (raw top-level identifiers are matched across files), with Blood-specific identifier validation
  (hard keywords rejected, contextual words and raw identifiers accepted) and a line-commenter for Ctrl+/
  (`//`, because Blood has no block comments). Companions are deliberately excluded from both (see
  limitations below).

## Requirements

- IntelliJ IDEA **2026.3 or newer** (`sinceBuild = 263`; there is no `untilBuild`).
- For building: a JDK 25 toolchain (Gradle's foojay resolver can provision one if it is missing) and
  network access on the first build for Gradle and IntelliJ Platform artifacts.

## Install from a ZIP

1. Build the plugin:

   ```bash
   ./gradlew buildPlugin
   ```

   The distributable is written to `build/distributions/ideablood-0.1.0.zip`.

2. In IntelliJ IDEA, open **Settings | Plugins**, click the gear icon, choose
   **Install Plugin from Disk…**, select the ZIP, and restart the IDE when prompted.

## Building and testing

The Gradle wrapper is pinned to Gradle 9.9.4; the IntelliJ Platform Gradle Plugin is 2.20.1 and Kotlin
is 2.4.10.

```bash
./gradlew test                                  # lexer, parser, highlighting, resolution, find-usages/rename tests
./gradlew buildPlugin                           # build the installable ZIP
./gradlew runIde                                # launch a sandbox IDE with the plugin installed
./gradlew verifyPluginProjectConfiguration verifyPluginStructure
./gradlew verifyPlugin                          # run JetBrains Plugin Verifier
```

All Gradle tasks use the same platform selection described below.

### Local IDE vs. remote IntelliJ Platform dependency

By default (neither setting below is present), the build resolves the portable unified distribution
`intellijIdea("2026.3.2")` from the JetBrains repositories. Nothing needs to be installed locally, but
Gradle downloads the IDE artifacts and caches them under `~/.gradle` and `.intellijPlatform/`.

To build against an already-installed IntelliJ IDEA 2026.3+, point the build at it with either the
Gradle property `localIdePath` or the environment variable `LOCAL_IDE_PATH` (`~/` is expanded):

```bash
./gradlew test buildPlugin -PlocalIdePath="$HOME/Applications/IntelliJ IDEA.app"
LOCAL_IDE_PATH="$HOME/Applications/IntelliJ IDEA.app" ./gradlew runIde
```

With a local IDE selected, `verifyPlugin` verifies against that installed IDE (`current()`); without
it, `verifyPlugin` uses `recommended()`, which may query/download other IDE builds from JetBrains.
`buildSearchableOptions` is disabled. Plugin Verifier reports are written under
`build/reports/pluginVerifier/`.

### Distribution contents

`buildPlugin` produces `build/distributions/ideablood-0.1.0.zip`, containing
`ideablood/lib/ideablood-0.1.0.jar`. The jar bundles classes, `META-INF/plugin.xml`, the Blood icon and the
colour-settings preview text. It does **not** bundle `kotlin-stdlib` (or coroutines): the IntelliJ
Platform provides them at runtime and the IntelliJ Platform Gradle Plugin excludes them from plugin
distributions by default. `kotlin.stdlib.default.dependency=false` disables the Kotlin plugin's implicit
stdlib dependency, while `build.gradle.kts` declares `implementation(kotlin("stdlib"))` explicitly so
compilation and tests see it.

## Architecture

| Area | Files |
| --- | --- |
| Language, file type, tokens | `BloodLanguage.kt`, `BloodFileType.kt`, `BloodTokens.kt`, `BloodIcons.kt` |
| Incremental lexer | `BloodLexer.kt` — hard keywords vs. contextual words, line/doc comments, shebang, numbers, char/ordinary/interpolated/raw/block/byte/C strings with restartable multi-line states, interpolation-hole skipping |
| Tolerant parser + PSI | `parser/BloodParser.kt`, `parser/BloodParserDefinition.kt`, `psi/BloodPsi.kt` — never reports syntax errors; wraps top-level items, signatures, fields, variants and pattern binders; records `CONTEXTUAL_KEYWORD` and `REFERENCE_EXPR` nodes |
| Name resolution | `resolve/BloodFileModel.kt` (per-file lexical scopes + top-level model, cached per file and rebuilt only when that file changes), `resolve/BloodResolver.kt` (resolution chain), `resolve/BloodProjectIndex.kt` (cached project-wide top-level snapshot), `resolve/BloodReference.kt` |
| Highlighting | `highlighting/BloodSyntaxHighlighter.kt` (lexer-driven), `highlighting/BloodAnnotator.kt` (contextual keywords, attribute names), `highlighting/BloodColorSettingsPage.kt` + `resources/org/bloodlang/intellij/blood-demo.txt` |
| Find Usages / Rename | `findusages/BloodFindUsagesProvider.kt`, `refactoring/BloodRenamePsiElementProcessor.kt`, `refactoring/BloodNamesValidator.kt`, `refactoring/BloodRefactoringSupportProvider.kt` |
| Commenter | `BloodCommenter.kt` (line comments only) |
| Registration | `src/main/resources/META-INF/plugin.xml` |

Resolution order for an identifier or the first segment of a dotted path:

1. lexical bindings visible at the reference offset (parameters, type parameters, `let`/`for`/`loop`/arm/
   closure/`is` binders);
2. top-level declarations in the same namespace (same file first, then an unambiguous public declaration
   from another file, then a unique same-namespace private declaration);
3. for dotted paths, the longest prefix that names a top-level declaration in a namespace
   (`shop.cart.Line` → namespace `shop.cart`, name `Line`).

Subsequent dotted segments resolve only when the preceding segment resolved to a type-like declaration
(struct, enum, trait, service, layer, bundle, type alias): enum variants, trait/service/layer operations,
and companions (`fn Line.total`, `layer Greeter.Plain`). Companion keys include their owner path
(`shop.Line.total`), so bare `total` or `shop.total` never resolve to `Line.total`.

The project-wide snapshot is built lazily from `FileTypeIndex` and cached; it is rebuilt after project PSI
changes and costs O(number of Blood files) to scan because each file is a plain PSI walk with no stub
index yet. Per-file models are cached individually and unchanged files are not re-parsed when another
file is edited. While the IDE is indexing (dumb mode) only the current file is consulted.

## Limitations (pre-alpha)

Blood itself is pre-alpha and evolving, so this plugin is intentionally conservative and will miss
things rather than point at wrong targets:

- **No type inference.** Member accesses on values (`value.field`, `value.method()`, results of calls,
  `self`, etc.) are deliberately left unresolved. Qualified forms that do not require inference — enum
  variants (`Status.Open`), companion functions (`Line.total`, `shop.Line.total`),
  trait/service/layer operations reached through a type name, and namespace-qualified paths — do resolve.
  Because companion keys carry their owner path, a bare `total` or `shop.total` never resolves to
  `Line.total`.
- **Rename where safe only.** Fields, enum variants and trait/service/layer operation declarations are
  not named elements and are not offered for rename, so a rename cannot leave references behind.
  Companions (`fn Line.price`, `layer Greeter.Plain`) stay navigable through qualified `Type.price` /
  namespace-qualified paths, but because value-receiver calls such as `line.price()` are intentionally
  unresolved without type inference, companions are deliberately excluded from Find Usages and from all
  rename entry points. Safe delete and extract refactorings are omitted. Destructuring parameter binders
  are parsed but intentionally given no scope, so they are neither resolved nor renameable.
- **Conservative ambiguity handling.** Duplicate or ambiguous cross-file declarations do not resolve
  instead of picking one; private items reached through a qualified name are visible only from their
  declaring file.
- **Lightweight parser.** The parser builds structure, scopes and references, not a full expression AST
  or operator tree; it never reports syntax errors and tolerates malformed input. Contextual keywords
  are only highlighted where the parser recognises their keyword position.
- **Lexical boundaries.** Blood has line comments only (`//`, `///` doc comments); `/*` is not a block
  comment. String interpolation holes (`$name`, `${expr}`) stay part of the string token and are not
  highlighted or resolved as code.
- **Indexing fallback.** Cross-file navigation depends on the IDE index; during dumb mode it falls back
  to the current file.
