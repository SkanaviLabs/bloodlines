# Verification

Date: 2026-12-25, for 1.1.1 and Blood 0.0.23, on macOS (Apple Silicon).

## Tests

`./gradlew test` with `BLOOD_COMPILER` set to Blood 0.0.23: **857 tests**, 0 failures, 0 errors, 0 skipped. With that
variable the run includes the end-to-end tests of New Project and of the run configurations with the real compiler. Without
it, as on GitHub, those do nothing.

## Official Blood release

`scripts/check-blood-release.sh` with Blood 0.0.23: all 6,135 files of the official repository parse without errors, the
vocabulary matches, and the plugin agrees with the compiler on 1,046 of 1,092 samples from Blood's parser tests. The other 46
are listed in `src/test/resources/blood-known-disagreements.txt`: refused code that the plugin does not report.

## Tried in IntelliJ IDEA 2026.3.2

Last done for 1.1.0 with Blood 0.0.22; nothing was tried by hand for 1.1.1.

In a sandbox IDE (`./gradlew runIde`) with the real toolchain:

- New Project: application (with Git), library and workspace; the files are staged and `blood check` accepts the library and
  the workspace. With a broken toolchain path the wizard says so and creates nothing.
- Gutter icons on `main`, `test` and `prop`, and their state after a run.
- Runs of saved configurations: a program, all tests, a test that does not exist, a package with a syntax error, `blood check`,
  and a project that pins a version that is not installed. The last one is reported and nothing is downloaded. All six were
  started together; only the results of the syntax error and of the pinned version were looked at.
- The test tree with passed, failed and refused tests, expected and actual values, and Rerun Failed Tests.
- A program started from its file, with its output and exit code in the console.
- The settings page, with a broken path.

This found one error that the tests had missed: the process was started on the event-dispatch thread. It is fixed, has a
test, and did not come back in the IDE.

## Plugin Verifier

`./gradlew buildPlugin verifyPluginProjectConfiguration verifyPluginStructure verifyPlugin`: **Compatible** with
IU-263.9005.84 (IntelliJ IDEA 2026.3.2), the only IDE verified. It reports one use of an experimental API,
`UIWizardUtil.runAfterOpened`, in the New Project wizard.

## Not verified

- By hand in the IDE: typing into the wizard, **Choose…**, the **Configure** and **Install** links of the error message, a real
  installation of a missing version, the run configuration editors, Stop, New Module, and the error
  color on the settings page.
- PyCharm, GoLand and other smaller IDEs, and Windows.
- `signPlugin` and `publishPlugin` were not run, and neither was the release workflow.
