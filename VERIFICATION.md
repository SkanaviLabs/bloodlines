# Verification

Date: 2026-12-24, on uncommitted changes based on `3e20e46`.

All commands ran with `-PlocalIdePath="$HOME/Applications/IntelliJ IDEA.app"` and succeeded.

## Tests

`./gradlew test --rerun`: **713 tests**, 0 failures, 0 errors, 0 skipped.

## Official Blood sources

`BloodCorpusTest` against `anomalyco/blood` v0.0.21: 5,959 files parsed, 0 with syntax errors.

## Plugin Verifier

`./gradlew buildPlugin verifyPluginProjectConfiguration verifyPluginStructure verifyPlugin`: **Compatible** with
IU-263.9005.84 (IntelliJ IDEA 2026.3.2). Only the locally installed IDE was verified.

## Not verified

- In a sandbox IDE, only the features shown in `marketplace/screenshots/` were exercised.
- `signPlugin` and `publishPlugin` were not run: there is no certificate or token.
- The corpus check below was not rerun.
- The GitHub Actions workflow has not run.
