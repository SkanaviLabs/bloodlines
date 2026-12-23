# Verification — Final Serial Clean Build (MAIN)

Date: 2026-12-23

## Commands

Run sequentially with `-PlocalIdePath="$HOME/Applications/IntelliJ IDEA.app"`:

1. `./gradlew clean`
2. `./gradlew test`
3. `./gradlew buildPlugin`
4. `./gradlew verifyPluginProjectConfiguration verifyPluginStructure`
5. `./gradlew verifyPlugin`

Result: all **BUILD SUCCESSFUL**.

## Tests

**522 tests across 30 suites**, 0 failures, 0 errors, 0 skipped:

| Suite | Tests |
| --- | ---: |
| AdvancedAstSemantics | 8 |
| Ambiguity | 11 |
| ContextualKeywordAst | 7 |
| DestructuringParameter | 9 |
| DumbModeProjectIndex | 5 |
| DuplicateDeclarationAnnotator | 8 |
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
| ParserConformance | 21 |
| ParserRegression | 4 |
| Parser | 19 |
| ProjectIndex | 6 |
| RefactoringRegistration | 4 |
| ResolutionRegression | 6 |
| Resolution | 64 |
| SafeDelete | 20 |
| SyntaxError | 20 |
| TypeInference | 55 |
| **Total** | **522** |

Suite names omit the `Blood` prefix and `Test` suffix.

Coverage includes full Pratt parser AST and diagnostics, semantic inference/member/field-label navigation, interpolation, all rename/find usages, safe delete/extract, duplicate diagnostics, and dumb-mode VFS fallback.

Report: `build/reports/tests/test/index.html`

## Plugin Verifier

- Plugin Verifier 1.411 verdict: **Compatible**
- Against: IU-263.9005.84 (IntelliJ IDEA 2026.3.2)
- Deprecated API: 22 usages (21 `ReadAction.compute` + 1 `SafeDeleteProcessorDelegate.findConflicts`)
- No compatibility, internal API, experimental API, or plugin structure problems reported.
- Report: `build/reports/pluginVerifier/IU-263.9005.84/report.html`
- Scope: only the locally installed IDE was verified; no remote or multi-IDE matrix was run.

## Artifact

- Path: `build/distributions/ideablood-0.1.0.zip`
- Size: 603271 bytes
- SHA-256: `8477f5f4763537f7b845c77e2ef3ab4f75715f26234c78894ca9f8cffe31c2b4`
- Subsequent rebuilds may produce different bytes and hash.

## Notes

- Only nonblocking local IDE layout warnings were observed; no plugin errors.
- No interactive `runIde` UI smoke test was performed.
