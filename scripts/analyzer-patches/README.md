# Stress exercise ECG window fix

`stress-exercise-window.patch` applies to StressILSpy commit `cc58a55` and changes
only `HyperQAnalysis/ExerciseEcgHandler.cs`, compiled into `HyperQAnalysisCli.exe`
through the CLI project's shared source links.

When the HR array starts with `NaN`, initializing the maximum from element zero
prevents every later comparison from finding a peak. The five-block averaging
window then starts at index -2. Initialize the maximum independently of the data,
skip `NaN` samples, and bound the window to the available ECG blocks. When there
is no valid peak, skip this averaging window. Existing averaging and licensing
logic are preserved.

Build an isolated source snapshot against the currently packaged dependencies:

```powershell
./scripts/build-stress-exercise-fix.ps1 -StressSource E:\git\StressILSpy
```

The script requires Git and Visual Studio MSBuild with .NET Framework 4.8 build
support. It retains the detached worktree under ignored `target/` and prints its
location. It does not modify the original source checkout, run an analysis, or
refresh the bundle automatically. After reviewing/testing the output, use the
printed `copy-analyzers.ps1 -PackageType stress -StressSource ...` command to
refresh the Stress bundle and manifest. Rest stays unchanged.

Validation on October 20, 2026 used a private temporary copy of an EDAN Stress
recording whose first two HR samples are `NaN`. The old CLI reproduced the
out-of-range exception at `complexCounts[windowIndex]`; the patched CLI completed
without that exception. Analysis and report CLIs both exited zero and produced
nonempty BSP, PDF, and XLSX files. Patient inputs, reports, and logs are excluded
from version control. Normal license checks remained active.

The engine catches this exception internally: the old CLI also exited zero and
produced reports locally. A failed server job still requires its job error and
report/storage logs to establish any additional failure after this caught error.
