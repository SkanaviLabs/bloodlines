# Verification

Date: 2026-12-24, for 1.0.3, on uncommitted changes based on `5413c02`.

All commands ran with `-PlocalIdePath="$HOME/Applications/IntelliJ IDEA.app"` and succeeded.

## Tests

`./gradlew test`, run as three parallel parts in copies of the project: **722 tests**, 0 failures, 0 errors.

## Official Blood sources

`BloodCorpusTest` against `anomalyco/blood` v0.0.21: 5,959 files parsed, 0 with syntax errors. This was measured for 1.0.2; the parser is
unchanged since.

## File missing from the IDE index

Reproduced in an isolated IDE: with the IDE closed, a file was moved out, the IDE was started and quit, and the file
was moved back. The IDE's file type index then left it out, also after another restart. With the fix, the same
project showed the duplicate declaration error again at the next start.

## Plugin Verifier

`./gradlew buildPlugin verifyPluginProjectConfiguration verifyPluginStructure verifyPlugin`: **Compatible** with
IU-263.9005.84 (IntelliJ IDEA 2026.3.2). Only the locally installed IDE was verified.

## Not verified

- In a sandbox IDE, only the features shown in `marketplace/screenshots/` were exercised, plus the editor colors in
  the Islands Light theme.
- `signPlugin` and `publishPlugin` were not run: there is no certificate or token.
- The corpus check above was not rerun.
