# Verification — Serial Clean Build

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

151 tests, 0 failures, 0 errors, 0 skipped:

| Suite | Tests |
| --- | ---: |
| FindUsagesRename | 23 |
| Highlighting | 8 |
| Lexer | 28 |
| NamesValidator | 3 |
| ParserRegression | 4 |
| Parser | 15 |
| ResolutionRegression | 6 |
| Resolution | 64 |

Report: `build/reports/tests/test/index.html`

## Plugin Verifier

- Plugin Verifier 1.411 verdict: **Compatible**
- Against: IU-263.9005.84 (IntelliJ IDEA 2026.3.2)
- Report: `build/reports/pluginVerifier/IU-263.9005.84/report.html`
- Scope: only the locally installed IDE was verified. The portable default can resolve IntelliJ IDEA 2026.3.2, but no remote or multi-IDE matrix was run.

## Artifact

- Path: `build/distributions/ideablood-0.1.0.zip`
- Size: 112,147 bytes
- SHA-256: `9e3a3fd5ea04d72dd3fa840f78e9c527dbe4d855b4a0949dea203698065cffc0`
- Subsequent rebuilds may produce different bytes and hash.

## Notes

- Only nonblocking local IDE layout and test logging warnings were observed; no plugin errors.
- No interactive `runIde` UI smoke test was performed.
