# Verification

Date: 2026-12-24, on uncommitted changes based on `3e20e46`.

All commands ran with `-PlocalIdePath="$HOME/Applications/IntelliJ IDEA.app"` and succeeded.

## Tests

`./gradlew test --rerun`: **686 tests across 39 suites**, 0 failures, 0 errors, 0 skipped.

| Suite | Tests |
| --- | ---: |
| AdvancedAstSemantics | 8 |
| Ambiguity | 11 |
| Completion | 29 |
| ContextualKeywordAst | 7 |
| Corpus | 1 |
| DestructuringParameter | 9 |
| DumbModeProjectIndex | 5 |
| DuplicateDeclarationAnnotator | 11 |
| EditorStructure | 12 |
| EscapeAnnotation | 4 |
| ExpressionAst | 21 |
| ExtractFunction | 25 |
| ExtractVariable | 23 |
| FieldLabelReference | 18 |
| FindUsagesRename | 24 |
| Highlighting | 9 |
| InterpolationHighlighting | 2 |
| InterpolationParser | 13 |
| InterpolationRename | 9 |
| InterpolationResolution | 7 |
| Lexer | 37 |
| MemberRename | 15 |
| MemberResolution | 49 |
| NamesValidator | 3 |
| Parser | 19 |
| ParserConformance | 21 |
| ParserGrammar | 14 |
| ParserRegression | 4 |
| ProjectIndex | 12 |
| RefactoringRegistration | 4 |
| RefactoringSafety | 25 |
| RenameSafety | 17 |
| Resolution | 64 |
| ResolutionRegression | 6 |
| SafeDelete | 28 |
| SemanticsRegression | 25 |
| SyntaxError | 20 |
| TypeInference | 55 |
| Typing | 20 |
| **Total** | **686** |

Suite names omit the `Blood` prefix and `Test` suffix. `Corpus` does nothing unless `BLOOD_CORPUS` is set.

## Official Blood sources

`BloodCorpusTest` against `anomalyco/blood` v0.0.21: 5,959 files parsed, 0 with syntax errors.

## Plugin Verifier

`./gradlew buildPlugin verifyPluginProjectConfiguration verifyPluginStructure verifyPlugin`: **Compatible** with
IU-263.9005.84 (IntelliJ IDEA 2026.3.2). Only the locally installed IDE was verified.

## Not verified

- The plugin was not tried in a running IDE (`runIde`).
- The GitHub Actions workflow has not run.
