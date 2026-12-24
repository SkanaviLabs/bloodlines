# Verification

Date: 2026-12-24, for 1.0.4 and Blood 0.0.22, on uncommitted changes based on `0c7d9ed`.

All commands ran with `LOCAL_IDE_PATH="$HOME/Applications/IntelliJ IDEA.app"` and succeeded.

## Tests

`./gradlew test`: **725 tests**, 0 failures, 0 errors. Four of them do nothing in this run; the next section covers them.

## Official Blood release

`scripts/check-blood-release.sh` with Blood 0.0.22:

- 5,994 source files parsed, 0 with syntax errors.
- 1,069 sources from Blood's parser tests given to the compiler and the plugin: they differ on 48, all listed in
  `src/test/resources/blood-known-disagreements.txt`. For 2 of them the plugin reports an error in valid code (closures
  in `match` guards); for 46 it does not report an error the compiler does.
- The compiler agrees with every sample in `BloodParserGrammarTest`.
- Keywords, operators and prelude names match.

## Plugin Verifier

`./gradlew buildPlugin verifyPluginProjectConfiguration verifyPluginStructure verifyPlugin`: **Compatible** with
IU-263.9005.84 (IntelliJ IDEA 2026.3.2). Only the locally installed IDE was verified. The built plugin's description
names Blood 0.0.22.

## Not verified

- The changes were not tried by hand in an IDE.
- Name resolution, type inference and completion of members have no comparison with the compiler.
- `signPlugin` and `publishPlugin` were not run, and neither was the release workflow.
