# Verification

Date: 2026-12-31, for 1.2.1 and Blood 0.0.30, on macOS (Apple Silicon).

## Tests

`./gradlew test` with `BLOOD_COMPILER` set to Blood 0.0.30: **899 tests**, 0 failures, 0 errors, 0 skipped, run as five
parts that together hold every test class. With that variable the run includes the end-to-end tests of New Project, of the
run configurations and of the debugger with the real compiler and LLDB. Without it, as on GitHub, those do nothing.

## Official Blood release

`scripts/check-blood-release.sh` with Blood 0.0.30: all 7,022 files of the official repository parse without errors, the
vocabulary matches, and the plugin agrees with the compiler on 1,178 of 1,224 samples from Blood's parser tests. The other 46
are listed in `src/test/resources/blood-known-disagreements.txt`: refused code that the plugin does not report.

## Tried in IntelliJ IDEA 2026.3.2

The debugger of 1.2.0, in a sandbox IDE with a copy of `marketplace/demo`, Blood 0.0.23 and the LLDB of Xcode 27.3, before
the merge with 1.1.7:

- Breakpoints set in the gutter, and none on an empty line; Debug from the gutter menu and the toolbar.
- Stepping, switching frames, the variables tree, inline values, hovering, and expressions, valid and not.
- A condition that holds and one that does not. Stop while paused, Rerun, the output in the console.
- A failed build with a link to the error, a cancelled build, and the messages for a script outside a package and for a
  missing `lldb-dap`.

This found two errors that the tests had missed: completion in the expression field repeated the typed text, and `Vec<i32>`
could show no elements. Both are fixed; the second has a test.

1.2.1 and 1.1.3 to 1.1.7 were not tried by hand; their changes are covered by the tests above.

For 1.1.2, in a sandbox IDE with a copy of [Bloodshot](https://github.com/anomalyco/bloodshot) 0.1.0 after
`bloodshot setup`, on a machine whose own Blood is 0.0.22:

- In Safe Mode the IDE offers no way to run a film. In the trusted project the film Celadon was built with the compiler in
  `.toolchain`, and it ran in the root of the checkout until it was stopped.
- Go to Declaration on `ui.clamp01` opened the function in `abi.blood`. The IDE did not show which copy that was; a temporary
  test with all Blood files of Bloodshot's `src`, `pkg` and `.toolchain` resolved it to `pkg/ui/gpu/abi.blood`.
- Names have the colors of their roles. After a switch from Safe Mode to trusted, colors and navigation were missing until
  the project was opened again. Whether the IDE or the plugin causes that was not examined.

The rest was last tried for 1.1.0 with Blood 0.0.22:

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
IU-263.9005.84 (IntelliJ IDEA 2026.3.2), the only IDE verified. It reports 89 uses of
experimental API: those of the debug adapter client of the platform (`com.intellij.platform.dap`), and
`UIWizardUtil.runAfterOpened` in the New Project wizard.

## Not verified

- By hand in the IDE: typing into the wizard, **Choose…**, the **Configure** and **Install** links of the error message, a real
  installation of a missing version, the run configuration editors, Stop, New Module, and the error
  color on the settings page.
- PyCharm, GoLand and other smaller IDEs, and Windows. The debugger on Linux, and with an LLDB other than that of Xcode.
- `signPlugin` and `publishPlugin` were not run by hand; the release workflow runs them.
