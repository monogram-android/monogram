# Signed-out startup and connection settings

This module generates Baseline/Startup Profiles and exercises cold startup and
opening/closing the empty Connection settings screen. It targets a separately
installed, non-debuggable, release-derived `org.monogram.benchmark` app. The
benchmark manifest removes Internet and notification permissions and overrides any local Telegram
credentials with synthetic values (`1`, `benchmark-offline`). No login, account,
proxy creation, message send, upload, or production app data is used.

Use an API 33+ dedicated device with English (US) locale, unlocked. The target
must be freshly installed or cleared; never change `TARGET_PACKAGE` to a real
installation. No seeded account is needed: the empty signed-out state is the
fixture. The benchmark fails if the expected screen is missing.

On a dedicated English (US) emulator, from the repo root (use `gradlew.bat`
on Windows), run the same phases as CI:

```sh
./gradlew :app:generateBaselineProfile -PtargetAbi=x86_64 -Pandroid.testInstrumentationRunnerArguments.class=org.monogram.benchmark.BaselineProfileGenerator
test -s app/src/main/generated/baselineProfiles/baseline-prof.txt
./gradlew :benchmark:connectedBenchmarkPerformanceAndroidTest -PtargetAbi=x86_64 -PskipNativeBuild=true -Pandroid.testInstrumentationRunnerArguments.class=org.monogram.benchmark.StartupBenchmark -Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR
```

In PowerShell, pass each `-Pandroid.testInstrumentationRunnerArguments...`
argument in single quotes and check the profile length with `Get-Item`. CI uses
a fresh emulator. UTP can uninstall the target after generation.
For a manual installation, first check `adb shell pm path org.monogram.benchmark`.
Only if that reports an installed package, clear it before local generation with
`adb shell pm clear org.monogram.benchmark`.

Explicit class filters keep the two generation tests separate from the three
measurement tests. The target omits notification permission so a first-launch
system permission dialog cannot block the signed-out readiness check.

For a physical ARM device, select `arm64-v8a` and omit the
`androidx.benchmark.suppressErrors=EMULATOR` argument. Skip native builds only after compatible
native libraries and generated bindings have been built. The profile plugin
creates `nonMinifiedPerformance` for collection and `benchmarkPerformance` for
measurements. Generated profiles are saved in
`app/src/main/generated/baselineProfiles` and consumed by release builds; review
and commit generated profiles after a successful run. Only the `performance` variant provides profiles to the shared main output.
Generation is explicit,
so normal builds do not require a connected device.

The two startup tests compare no compilation with required Baseline Profile
compilation. The separate frame test opens and closes Connection settings.
CI generates profiles, checks they are nonempty, rebuilds the target with them,
and runs all three benchmarks. JSON, test reports, profiles, and Perfetto traces
are retained as workflow artifacts; inspect traces for startup/frame work.
CI suppresses only the emulator warning. Emulator results validate the harness
and profile packaging; they do not establish performance improvements. Use a
physical device and controlled repeated measurements to assess timings. This
journey does not cover signed-in chat lists, history, media, or multi-account
startup.

Setup follows AndroidX guidance:
- [Create Baseline Profiles](https://developer.android.com/topic/performance/baselineprofiles/create-baselineprofile)
- [Configure generation](https://developer.android.com/topic/performance/baselineprofiles/configure-baselineprofiles)
- [Write a Macrobenchmark](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-overview)

Pinned Benchmark/plugin 1.5.0 and ProfileInstaller 1.4.1 are published AndroidX
versions. AGP 9 supplies Kotlin; the module does not apply a second Kotlin Android
plugin. The benchmark variant retains release optimization and debug signing.
