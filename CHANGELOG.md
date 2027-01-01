# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

## [1.2.1]

### Added

- Support for Blood 0.0.30. All 7,022 files of the official repository parse without errors. Its syntax and the public API of
  its standard library are those of 0.0.29, so nothing had to change for it.

### Changed

- The film and the screenshots on the Marketplace page show the debugger.

### Fixed

- Cancelling a debug build, or the start of a program or test, in the moment the process starts no longer leaves that
  process running.

Blood 0.0.30 refuses projects that pin an older version in `toolchain:`, and programs that reassign a borrowed variable while
a slot borrowed from it is still in use. The plugin does not report either while you type; they show when the code is run.

## [1.2.0]

### Added

- Debugging of programs with LLDB (`lldb-dap`), from the Debug button and the gutter menu of `main`: line breakpoints with
  conditions, stepping, the call stack, variables, inline values and expressions. Compiler errors are shown in the Debug
  window, with links.
- In the debugger, structs show their fields, `str` its text and `Vec` its elements, with the type names of Blood.

Not supported: debugging tests, script files outside a package and console input. The values of enums, `Option` and `Result`
are not shown, because Blood's debug information does not describe them. Debugging needs LLDB 18 or newer, which comes with
Xcode and its command line tools, and was tried only on macOS.

## [1.1.7]

### Added

- Support for Blood 0.0.29. All 7,018 files of the official repository parse without errors.
- `@sealed` on a `struct`, `trait` or `service`. Anywhere else, twice or with parentheses it is reported as an error.
- `Option.view_of` and `Vec.sorted_by_key` in completion and type inference.

### Changed

- Reported as errors, as Blood 0.0.29 does: `pub impl`, and `pub` or `priv` on the operations of an `impl` or a `layer`. Their
  visibility is that of the trait or service. Completion no longer offers the two words there.

## [1.1.6]

### Added

- Support for Blood 0.0.28 and 0.0.27. All 6,800 files of the official repository parse without errors.
- Operations of a `service` take default parameter values: `service S { fn m(a: i32 = 1) }`.
- `Box.into_inner` in completion and type inference.
- A layer's state, `let n: T = ..`, resolves from the layer's operations and from the `let` and `defer` steps after it, in
  completion, Find Usages, Rename and type inference too.

### Changed

- After `is` in a condition, braces with a field such as `a: 1` or `..` always belong to the pattern, as in
  `if d is .Open { since: 42 } == true { .. }`.
- Reported as errors, as Blood 0.0.27 and later do: tests and properties with an empty name.
- When a workspace holds a second copy of one of its packages, such as vendored sources or an installed toolchain, names
  resolve to the package that `workspace.blood` lists in `members`, in completion and Go to Class/Symbol too. Code inside
  a copy sees the copies. This replaces the rule of 1.1.2 that skipped every `.toolchain` directory.
- A pinned Blood version comes only from the Blood toolchain itself, for Bloodshot as for every other project: a missing one
  is reported with a link that installs it. The lookup in Bloodshot's `.toolchain` directory is gone.

## [1.1.5]

### Added

- Support for Blood 0.0.26. All 6,553 files of the official repository parse without errors.
- `[x for x in move xs]` takes its items out of the source.
- In a quote, a pattern on a spliced type takes positional fields: `$t.$v(val)`, `$t.Some(a, b)`.
- `Option.cloned` in completion and type inference.
- Completion of field names in patterns also works after the first letters and in `let P { .. } = p`.

### Changed

- A shorthand field in a pattern always declares a variable, as in Blood 0.0.26: `P { LIMIT }` no longer refers to a constant
  `LIMIT`. Write `P { LIMIT: LIMIT }` to compare with it.
- A line that starts with `is:` is a field, parameter or argument named `is`, not a test of the line before.
- Reported as errors, as Blood 0.0.26 does: member names with a prefix, such as `fn S.a()` in `service S`.

### Fixed

- `if a.is && P { x } is P { .. } { .. }`: a member named `is` no longer hides the struct literal after it.

## [1.1.4]

### Added

- Support for Blood 0.0.25. All 6,248 files of the official repository parse without errors. This Blood release fixes the
  compiler and does not change the syntax or the standard library, so the plugin works as in 1.1.3.

## [1.1.3]

### Added

- Support for Blood 0.0.24. All 6,248 files of the official repository parse without errors.
- `try` and `provide` name values where no operand or block follows them: `if provide { a() }`, `f(try)`, `try += 1`.
- The fallback of `??` may start on the next line.
- `let` accepts alternatives that start with a name, as in `let None | Some(_) = x else { return }`, and contextual words at
  the start of a pattern, as in `let default.S { x } = s`.
- `buf` without `<` and contextual words after `dyn` and in bounds name types and traits: `buf.S`, `dyn view.T`,
  `<T: scope.T>`.
- Contextual words and keywords after a dot tag strings: `from"users"`, `sql.where"id = 1"`, `view"v"`.

### Changed

- A line that starts with `is(` calls a function named `is`. `is (a, b)` still tests the value on the line before.
- Reported as errors, as Blood 0.0.24 does: a built-in type form as a trait (`dyn simd<u8, 4>`, `<T: dyn Shape>`), a head
  such as `try` before a `{` on the next line, and a `..$stmts` splice without a `;` or line break after it.

### Fixed

- `t. 0.1` and `t.` with `0.1` on the next line are two tuple indexes, not a decimal number.
- Capitalized names between the alternatives of a `let` or `for` pattern are variants, not new variables.

## [1.1.2]

### Fixed

- In a checkout of [Bloodshot](https://github.com/anomalyco/bloodshot), names of the shared packages did not resolve
  after `bloodshot setup`, which leaves a second copy of them in `.toolchain`. That directory is now skipped.
- Bloodshot's own compiler in `.toolchain` is used when the pinned version is not installed otherwise. It runs only in
  trusted projects.
- Programs and tests of Bloodshot's `src` and `tools` packages start in the root of the checkout, where their assets are.

## [1.1.1]

### Added

- Support for Blood 0.0.23. All 6,135 files of the official repository parse without errors.
- `..base` after the labels of a call, as in `f(1, gap: 8, ..base)`.

### Changed

- The closure type `(T) => R`, which Blood 0.0.23 removed, is reported as an error. Write `(T) -> R`.
- Braces after `is` in a condition follow the rules of Blood 0.0.23. `if w is .A { x } | .B { x } { .. }` tests
  alternatives with fields, and after `if m is .Idle {}` a block on the next line is a statement of its own.
- New Project suggests a lowercase package name, as `blood new` now does, and refuses the name of an application whose
  last part does not start with a lowercase letter.

### Fixed

- Two comparisons with a closure inside a `match` guard were reported as errors.

## [1.1.0]

### Added

- **New Project | Blood** creates an application, a library or a workspace with `blood new`. Files that already exist
  are never overwritten.
- Run configurations for programs (`blood run`), tests (`blood test`) and other commands such as `blood check`, with
  gutter icons on `main`, `test` and `prop`. Tests are shown in the test tree with expected and actual values,
  navigation to the source and Rerun Failed Tests. File locations in the output are links.
- Detection of the Blood toolchain in `$BLOOD_HOME`, its default directory and the `PATH`, and a page for another
  path: Settings | Languages & Frameworks | Blood. Editing still needs no toolchain.
- A pinned toolchain version that is missing is reported with a link that installs it. The plugin never lets `blood`
  download a version by itself.

## [1.0.4]

### Added

- Support for Blood 0.0.22. All 5,994 files of the official repository parse without errors.
- An error for a compound assignment to a call result or a slice, such as `f()[0] += 1`.
- Completion of the prelude type `Malformed`.
- A check of the plugin against an official Blood release (`scripts/check-blood-release.sh`), including a comparison
  with the compiler, and a workflow that publishes approved releases.

### Fixed

- `..$fields` in a pattern or in a tested struct literal inside `quote` was reported as an error.

## [1.0.3]

### Added

- Names are coloured by role: function declarations and calls, types, built-in types, type parameters, constants,
  enum variants, fields, parameters and namespaces. Each has its own entry in Settings | Editor | Color Scheme |
  Blood, with defaults for light and dark schemes. Before, all of them looked like plain text. Signatures in
  hover documentation use the same colours.

### Fixed

- A Blood file that was moved away and back while the IDE was closed could stay missing from the project, even
  after a restart: its duplicate declarations were not reported and its names did not resolve. The IDE's file
  index had lost the file. The plugin now compares that index with the project's files and has it repaired.

## [1.0.2]

### Added

- Code completion for names in scope, namespace declarations, members after `.`, leading-dot variants of the
  expected type, struct-literal and pattern field labels, and keywords where the grammar accepts them. It also
  works while the IDE is indexing.
- Matching and automatic pairing of `()`, `[]`, `{}`, `${}` and `"`, inside strings and interpolation holes too.
- Code folding for bodies, member lists, runs of doc comments and block strings.
- Structure view, breadcrumbs and icons for declarations.
- Go to Class and Go to Symbol.
- Hover and Quick Documentation with signatures, inferred types and `///` comments.
- A New | Blood File action that fills in the namespace of the package.
- Indentation on Enter and for a closing bracket typed on its own line, and continuation of `///` comments.
  Token spacing and string content are never changed.
- Errors for string, byte string, C string and character escapes that the compiler refuses.
- Continuous integration that tests, builds and verifies the plugin.
- A `runInstalledIde` Gradle task that installs the plugin into your own IDE and starts it (macOS).
- An opt-in test that parses a checkout of the Blood repository (`BLOOD_CORPUS`).
- Apache License 2.0, with `LICENSE` and `NOTICE` included in the plugin jar.

### Changed

- The plugin is now called **bloodlines** (previously Blood Language Support).
- The parser was rewritten against the Blood 0.0.21 grammar. All 5,959 files of the official repository parse
  without errors; before, about half of the files checked reported false ones, including `package.blood`.
- Syntax that Blood refuses is now reported, for example destructuring parameters, `self` parameters, inherent
  `impl` blocks and constants without a type.
- A package may declare each name once, whatever its kind or visibility. Duplicates were only reported when
  kind and visibility matched. Equal names in different packages, such as generated copies, are not reported,
  and a name resolves to the declaration of its own package first.
- Files in directories such as `build` and `generated` are indexed unless the IDE excludes them.
- The plugin vendor is now AI Security Engineering LLC d/b/a Skanavi.
- The plugin ID is now `com.skanavi.bloodlines`.

### Fixed

- Parsing time no longer grows quadratically inside `if`, `while`, `for` and `match` bodies.
- An unfinished type such as `Vec<` no longer hides the declarations after it.
- Stack overflows on cyclic constants and type aliases, and exponential inference on chained calls.
- Nested patterns, type aliases, map and call types, and fields and methods with the same name resolve correctly.
- Methods from another file's `impl` resolve while the IDE is indexing, and files moved out of the project
  no longer resolve.
- Rename expands shorthand fields, renames an operation with its implementations, and reports conflicts.
- Extract Variable and Extract Function refuse selections that would change what the code does, and write
  inferred types and `needs`/`fails` clauses.
- Safe Delete checks call sites and implementations, keeps side effects, and refuses while the IDE is indexing.

## [0.1.0]

### Added

- Syntax highlighting with a color settings page, including interpolation holes and contextual keywords.
- Expression parser with syntax diagnostics and error recovery.
- Go to Declaration backed by native type inference, Find Usages and Rename.
- Safe Delete, Extract Variable and Extract Function.
- Diagnostics for duplicate top-level declarations.
- Line commenting.
