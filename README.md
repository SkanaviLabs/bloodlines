# bloodlines: Blood for IntelliJ IDEA

Native IntelliJ IDEA support for the [Blood](https://blood-lang.org/) programming language:
`.blood` source files, including `package.blood` and `workspace.blood` manifests.

**Plugin page:** <https://plugins.jetbrains.com/plugin/37719-bloodlines>

The editor features are self-contained. They do **not** need the `blood` compiler, a toolchain install, or a
language server; lexing, parsing, name resolution, type inference and refactoring are implemented natively on
the IntelliJ Platform. Only running code and creating projects use an installed Blood toolchain.

> [!NOTE]
> This repository is automated: it checks daily for new Blood releases and adopts their syntax and language
> changes. Please report bugs and requests in [issues](https://github.com/SkanaviLabs/bloodlines/issues);
> external pull requests are not accepted.

## Features

- **Syntax highlighting** for hard reserved keywords, contextual keywords in their keyword positions
  (`pub`, `is`, `in`, `needs`, `trait`, `impl`, `service`, `assert`, `try`, …), attributes and attribute
  names, doc and line comments, numbers, characters, ordinary/interpolated/raw/block/byte/C strings
  (including literal newlines in ordinary/byte/C strings), the `$` splice token, `@#hex` pins, ellipsis
  (`...`), tuple numeric member indexes (`pair.0`), raw identifiers (`r#type`), operators and brackets.
  String interpolation holes (`$name`, `${expr}`) are highlighted as code — including contextual keywords
  and attribute names inside holes — while string delimiters and literal pieces keep the string colour.
  Names are coloured by role: function declarations and calls, types, built-in types, type parameters,
  constants, enum variants, fields, parameters and namespaces. Local variables stay plain.
  A **Settings | Editor | Color Scheme | Blood** page previews all colours (see
  `examples/color-preview.blood`).
- **Parsing and syntax diagnostics**:
  - a full expression AST with Pratt-style operator precedence and associativity: assignments, ranges,
    `??`, logical/bitwise/shift/arithmetic/comparison/equality operators, `is` pattern tests, unary and
    postfix operators, calls, field and index expressions, type applications, struct literals, tuples,
    lists and comprehensions, generic calls and turbofish, trailing closures, `match`, `try`/`catch`, `if`
    and `loop` expressions, `return`/`break`/propagate, splice/quote/pin expressions, and tagged strings;
  - `move` expressions, leading-dot enum variants, struct field labels and shorthand fields, patterns,
    raw identifiers, and contextual keywords wrapped only in the positions where
    they act as keywords;
  - ordinary and block strings parsed into string pieces and `STRING_HOLE` expression nodes, so `$name`
    and `${expr}` holes contain normal Blood expressions, including nested strings;
  - syntax errors reported as editor annotations, with recovery to the next statement, parameter, field,
    arm or declaration so the rest of the file continues to parse;
  - errors for string, byte string, C string and character escapes that the compiler refuses.
- **Go to declaration** (native PSI references backed by the incremental project index):
  - all top-level declarations: functions, structs, enums, constants, type aliases, traits, services,
    layers, bundles, companions and qualified layers;
  - function parameters, type parameters, `let` / `for` / `loop` binders, match / catch / closure pattern
    binders, and `if` / `while … is` binders, with separate scopes for `test` and `prop`. Blood has no
    destructuring parameters: they are syntax errors, but the names in them still resolve;
  - lexical scoping with nested block shadowing, the `let x = x + 1` right-hand-side rule, raw
    identifiers, and companion names (`Line.total`, `Greeter.Plain`);
  - qualified names (`Enum.Variant`, `Type.op`, `namespace.Type`, owner-qualified companions such as
    `shop.Line.total`) and cross-file resolution inside the same namespace;
  - semantic member resolution for value receivers: fields, methods, impl/trait/service/layer operations,
    companions and call chains (`line.qty`, `line.price()`, `make_point().x`, `p.scale(2).x`), anchored
    to the receiver's inferred type;
  - type inference over literals, annotations, struct and enum constructors, function/method return types,
    aliases, `self`/`Self`, generic parameters and substitution, prelude types (`str`, `Vec`, `Option`,
    `Result`, `buf`), destructuring binders, `if`/`loop` result types, `catch` binders and `fails`
    clauses, `move` operands, tagged strings, `Type<T>.member` applications and leading-dot variants
    resolved from their expected type;
  - struct/variant field labels and shorthand fields (`Point { x: 1 }`, `Point { x }`) in expressions and
    patterns resolve to the field of the inferred owner type;
  - references inside string interpolation holes (`$name`, `${expr}`) resolve as ordinary code.
- **Find Usages and Rename** for top-level declarations, free functions, companions and qualified layers,
  struct fields, enum variants, trait/service/layer/impl operations, parameters, type parameters, local
  binders and destructuring binders, with Blood-specific identifier validation (hard keywords rejected,
  contextual words and raw identifiers accepted) and a line-commenter for Ctrl+/ (`//`, because Blood has
  no block comments). Member declarations, field labels/shorthand, leading-dot variants and interpolation
  references are included; renames preserve string literal content, escapes, raw/byte/C strings and
  unrelated text. Shorthand fields expand (`Point { x }` becomes `Point { x: y }`), a trait or service
  operation is renamed together with its implementations, and names that would clash or be captured are
  reported as conflicts.
- **Refactorings**:
  - **Safe Delete** for Blood declarations (top-level items, companions, fields, parameters and local
    binders). It checks native references, call-site arguments, trait/impl counterparts and unresolved
    member/label occurrences, refuses deletion when any exist or while the IDE is indexing, keeps
    initializers with side effects, and removes attached doc comments and attributes;
  - **Extract Variable** (`let name = expr`) into the innermost enclosing block, with optional safe
    replacement of identical side-effect-free occurrences, name validation and collision avoidance. It
    refuses selections that are not one whole expression, and code whose evaluation it would make
    unconditional or reorder;
  - **Extract Function** from an expression or complete statements, inferring typed parameters, the
    return type and `needs`/`fails` clauses, returning an escaping `let` binding, and generating a companion helper when invoked in a
    companion; unsafe extractions are rejected with an explanation;
  - available from the **Blood Refactorings** submenu (Refactor menu and editor context menu) and, through
    `RefactoringSupportProvider`, from the platform Introduce Variable, Extract Method and Safe Delete
    entry points.
- **Code completion** for names in scope, namespace declarations, members after `.`, leading-dot variants,
  struct-literal and pattern field labels, and keywords, also while the IDE is indexing.
- **Editor support**: bracket and quote pairing, code folding, structure view, breadcrumbs, Go to
  Class/Symbol, and indentation and `///` continuation on Enter. There is no code formatter.
- **Hover and Quick Documentation**: the signature, the `///` comment rendered as Markdown, and the namespace
  or owner. Types list their members, locals, `self` and prelude members show their inferred type, and a
  generic field also shows its type at that usage. Works while the IDE is indexing.
- **New | Blood File** creates a file that starts with the namespace of its package: the one the neighbouring
  files share, otherwise that of the parent folders up to the package root, otherwise the `name` in
  `package.blood`. Folder names are not appended, because Blood subfolders keep their parent's namespace. The
  text can be changed under **Settings | Editor | File and Code Templates | Code**.
- **New Project | Blood** runs `blood new` for an application, a library or a workspace with a first package. Files
  that already exist in the directory are never overwritten.
- **Run configurations** of the type **Blood**:
  - *Program* (`blood run`) for a function of a package or a script file, *Test* (`blood test`) for the project, a file
    or a single test, and *Command* for `check`, `build`, `lint` and other verbs;
  - gutter icons and context menu entries for `main`, `test` and `prop`, and for files and directories with tests;
  - a test tree with expected and actual values, captured output, compile errors of refused tests, navigation and
    Rerun Failed Tests. `blood test` reports at its end, so the tree fills only then and shows no durations;
  - links for the `file:line:column` locations in the output.
- **Debugging** of programs with LLDB: the Debug button on a *Program* configuration builds it with `--symbols` and starts it
  under `lldb-dap`:
  - line breakpoints with conditions, stepping, the call stack, variables and expressions;
  - structs show their fields, `str` its text and `Vec` its elements. Blood's debug information does not describe enums,
    `Option` and `Result`, so their values are not shown, and it frees a value after its last use, so a variable may
    show leftovers after that line;
  - expressions and conditions are evaluated by LLDB in C++ syntax: `p.x + 1` works, calls of Blood functions do not;
  - not supported: tests (`blood test` has no debug information), script files outside a package, and input from the console;
  - `lldb-dap` is taken from the `PATH`, and on macOS otherwise from Xcode or its command line tools. Tried only on macOS.
- **Toolchain detection**: the path under **Settings | Languages & Frameworks | Blood** if there is one, otherwise
  `$BLOOD_HOME`, the default directory (`~/.blood`, on Windows `%LOCALAPPDATA%\Programs\Blood`) and the `PATH`.
  `blood` chooses the version that a project pins with `toolchain`. A missing one is downloaded only after a click
  on **Install**: the plugin always sets `BLOOD_TOOLCHAIN_AUTO=0`. Windows is untested.
- **Duplicate declaration diagnostics**: a package may declare each qualified name once, whatever its kind
  or visibility. Without a `package.blood`, only duplicates within one file are reported. Violations are annotated as errors on their name identifier, using the current project snapshot in both
  smart and dumb mode; resolution follows the same duplicate-selection rules and leaves ambiguous names
  unresolved. A copy of a package that `workspace.blood` lists, such as vendored sources, does not make names ambiguous:
  code sees the listed package, and code inside a copy sees the copies.

Screenshots are in [`marketplace/screenshots/`](marketplace/screenshots); release steps are in
[`marketplace/PUBLISHING.md`](marketplace/PUBLISHING.md).

## Requirements

- IntelliJ IDEA **2026.3 or newer** (`sinceBuild = 263`; there is no `untilBuild`).
- For running code and creating projects: a [Blood](https://github.com/anomalyco/blood) toolchain; checked with 0.0.29.
- For building: a JDK 25 toolchain (Gradle's foojay resolver can provision one if it is missing) and
  network access on the first build for Gradle and IntelliJ Platform artifacts.

## Install from a ZIP

1. Build the plugin:

   ```bash
   ./gradlew buildPlugin
   ```

   The distributable is written to `build/distributions/bloodlines-<version>.zip`.

2. In IntelliJ IDEA, open **Settings | Plugins**, click the gear icon, choose
   **Install Plugin from Disk…**, select the ZIP, and restart the IDE when prompted.

## Building and testing

The Gradle wrapper is pinned to Gradle 9.9.4; the IntelliJ Platform Gradle Plugin is 2.20.1 and Kotlin
is 2.4.10.

```bash
./gradlew test                                  # lexer, AST/parser, inference, resolution, interpolation, refactoring and index tests
./gradlew buildPlugin                           # build the installable ZIP
./gradlew runIde                                # launch a sandbox IDE with the plugin installed
./gradlew runInstalledIde -PlocalIdePath=...    # install into your own IDE and start it (macOS; quit the IDE first)
./gradlew verifyPluginProjectConfiguration verifyPluginStructure
./gradlew verifyPlugin                          # run JetBrains Plugin Verifier
```

To check the plugin against an official [Blood](https://github.com/anomalyco/blood) release, run:

```bash
scripts/check-blood-release.sh          # the newest release, or name one: 0.0.22
```

It parses every file of the release, compares the plugin with the compiler on the sources in Blood's own
parser tests, and compares keywords and prelude names. `bloodVersion` in `gradle.properties` is the release
the plugin supports; [docs/blood-releases.md](docs/blood-releases.md) describes how it is raised.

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

`buildPlugin` produces `build/distributions/bloodlines-<version>.zip`, containing
`bloodlines/lib/bloodlines-<version>.jar`. The jar bundles classes, `META-INF/plugin.xml`, `META-INF/LICENSE`,
`META-INF/NOTICE`, the Blood icon and the colour-settings preview text. It does **not** bundle `kotlin-stdlib` (or coroutines): the IntelliJ
Platform provides them at runtime and the IntelliJ Platform Gradle Plugin excludes them from plugin
distributions by default. `kotlin.stdlib.default.dependency=false` disables the Kotlin plugin's implicit
stdlib dependency, while `build.gradle.kts` declares `implementation(kotlin("stdlib"))` explicitly so
compilation and tests see it.

## Architecture

| Area | Files |
| --- | --- |
| Language, file type, tokens | `BloodLanguage.kt`, `BloodFileType.kt`, `BloodTokens.kt`, `BloodIcons.kt` |
| Incremental lexer | `BloodLexer.kt` — hard keywords vs. contextual words, line/doc comments, shebang, numbers, char/ordinary/raw/block/byte/C strings with restartable multi-line states, and interpolation holes lexed as ordinary Blood code alongside string pieces |
| Parser + PSI | `parser/BloodParser.kt` (entry point), `BloodTokenCursor.kt`, `BloodLookahead.kt`, `BloodParsingLexer.kt`, `BloodDeclarationParser.kt`, `BloodTypeParser.kt`, `BloodExpressionParser.kt`, `BloodControlFlowParser.kt`, `BloodPatternParser.kt`, `psi/BloodPsi.kt` — Pratt/precedence expression AST, declaration and pattern structure, string interpolation holes as expression nodes, contextual keyword positions, field labels and destructuring binders, syntax error reporting with recovery to the next statement or declaration |
| Semantic model | `semantics/BloodTypes.kt`, `semantics/BloodExpressionInference.kt`, `semantics/BloodMemberResolver.kt`, `semantics/BloodSemanticIndex.kt`, `semantics/BloodTypeSyntax.kt`, `semantics/BloodLookup.kt`, `semantics/BloodPatterns.kt`, `semantics/BloodInferenceMemo.kt`, `semantics/BloodSemantics.kt` — type inference over expression, pattern and binding nodes; generic substitution; impl/trait/service/layer/companion member lookup; leading-dot expected-type resolution and field-label targets |
| Name resolution | `resolve/BloodFileModel.kt` (per-file lexical scopes, top-level declarations and members, cached per file and rebuilt only when that file changes), `resolve/BloodResolver.kt` (resolution chain), `resolve/BloodFieldReference.kt` (field labels, shorthand fields and pattern shorthand), `resolve/BloodProjectIndex.kt` (incremental project-wide top-level snapshot), `resolve/BloodReference.kt` |
| Project index and diagnostics | `index/BloodDeclarationSelection.kt` (deterministic duplicate selection and duplicate groups), `index/BloodWorkspaceFiles.kt` (workspace inventory and filtering), `index/BloodPackages.kt` (package membership), `highlighting/BloodDuplicateDeclarationAnnotator.kt` (duplicate declaration error annotations) |
| Highlighting | `highlighting/BloodSyntaxHighlighter.kt` (lexer-driven, interpolation code vs. string pieces), `highlighting/BloodAnnotator.kt` (contextual keywords, attribute names and names by role, including inside holes), `highlighting/BloodNameRoles.kt` (the role of a name), `resources/colorSchemes/` (default colours for light and dark schemes), `highlighting/BloodColorSettingsPage.kt` + `resources/org/bloodlang/intellij/blood-demo.txt` |
| Find Usages / Rename | `findusages/BloodFindUsagesProvider.kt`, `refactoring/BloodRenamePsiElementProcessor.kt`, `refactoring/BloodNamesValidator.kt`, `refactoring/BloodRefactoringSupportProvider.kt` |
| Refactorings | `refactoring/delete/` (Safe Delete processor, delegate, handlers and action), `refactoring/extract/` (Extract Variable, Extract Function, handlers, actions and selection analysis), `refactoring/extract/BloodRefactorPsi.kt` |
| Editor | `editor/` (completion, brace matcher, quotes, Enter and indentation, folding, structure view, breadcrumbs, Go to Class/Symbol), `BloodCommenter.kt` (line comments only) |
| Hover | `documentation/BloodDocumentationTarget.kt`, `documentation/BloodDocumentationRenderer.kt` |
| New file | `newfile/BloodNewFileAction.kt`, `newfile/BloodNamespaceSuggester.kt`, `resources/fileTemplates/internal/Blood File.blood.ft` |
| Toolchain | `toolchain/` (detection, pinned versions, command lines, installation on request, settings page) |
| Run configurations | `run/` (configurations and editors, producers and gutter icons, `BloodProgramRunner.kt`, which starts `blood` off the event-dispatch thread, test report and tree, console links) |
| New project | `newproject/` (wizard for IntelliJ IDEA, generator for the smaller IDEs, `blood new` in a temporary directory) |
| Registration | `src/main/resources/META-INF/plugin.xml` and the files it includes: `blood-refactoring.xml`, `blood-toolchain.xml`, `blood-run.xml`, `blood-project.xml` |

Resolution order for an identifier or the first segment of a dotted path:

1. lexical bindings visible at the reference offset (parameters, pattern binders, type parameters,
   `let`/`for`/`loop`/arm/closure/`is` binders), using the `let x = x + 1` right-hand-side rule;
2. top-level declarations in the same namespace: a unique declaration in the same file, otherwise a
   unique public declaration from another file, otherwise a unique declaration in that namespace
   (including a private one);
3. for dotted paths, the longest prefix that names a top-level declaration, relative to the current
   namespace first and then absolute (`shop.cart.Line` → namespace `shop.cart`, name `Line`). Parent
   namespaces are not searched, and `std.` is always absolute. A qualified lookup selects a unique public
   declaration; if several public declarations match, a unique same-file one is selected; without a
   public declaration, a private item is visible only from its declaring file.

Subsequent segments are resolved by `BloodResolver` through the semantic receiver flow rather than a
type-like check on the previous segment alone. A type qualifier resolves enum variants, trait/service/
layer operations and companions (`fn Line.total`, `layer Greeter.Plain`); a value receiver resolves the
fields, impl/trait/service/layer operations and companion methods declared for its inferred type
(`line.qty`, `line.price()`, `make_point().x`). The receiver is threaded through calls,
field accesses, index expressions, `if`/`loop`/`catch` results, `move`, tagged strings, generic
applications such as `Type<T>.member`, and leading-dot variants resolved from their expected type.
Member lookup is anchored to the resolved receiver type and does not fall back to an unrelated
same-named declaration. Companion keys include their owner path (`shop.Line.total`), so bare `total` or
`shop.total` does not resolve to `Line.total`.

`BloodProjectIndex` maintains the project-wide snapshot lazily and incrementally. In normal mode it
enumerates Blood files through `FileTypeIndex`; in dumb mode or when the index is not ready
(`IndexNotReadyException`) it uses an index-independent VFS workspace inventory inside project content
roots. Both modes hold the same files: everything in project content except directories excluded in the
IDE and `.blood` stores. The fallback inventory is seeded from the last successful index result when available, and
a VFS walk needed on the event-dispatch thread is scheduled in the background while the last cached
snapshot is served. Per-file declaration contributions are cached and rebuilt only when that file is
edited or created; PSI and VFS listeners mark changed, deleted, moved and renamed files dirty, while
project content-root changes reset the cache. Smart and fallback snapshots share the same per-file
contributions, so entering or leaving dumb mode retains declaration data. Duplicate declarations are
grouped by qualified name within a package, from the current snapshot; every declaration in a
duplicate group receives an error annotation on its name identifier, and lookups that cannot select a
single legal declaration remain unresolved instead of choosing one arbitrarily.

## Language behavior

Blood has line comments only: `//` runs to the end of the line and `///` / `////` start doc comments;
`/*` is not a block comment. String interpolation holes (`$name` and `${expr}`) are Blood code, not
literal text: they are parsed as expressions, highlighted as code, and participate in navigation, Find
Usages and Rename. The parser reports syntax errors as annotations and recovers at statement, parameter,
field, arm and declaration boundaries so subsequent code remains usable. The plugin operates on the
project's Blood files directly and is self-contained: lexing, parsing, semantic inference, resolution,
diagnostics and refactorings run on the IntelliJ Platform without invoking the `blood` compiler or a
language server. The compiler is started only by run configurations, New Project and the check of the
toolchain's version.

## License

Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi.

Licensed under the [Apache License, Version 2.0](LICENSE). See also [NOTICE](NOTICE).
