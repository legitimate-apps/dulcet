# Toolchain matrix

`gradle/libs.versions.toml` is the machine-readable source of truth. Build files consume its entries;
CI checks the Apple values duplicated in Xcode's native project format.

## Pinned matrix

| component | pin | source and compatibility note |
|---|---:|---|
| Kotlin / Kotlin Multiplatform | 2.4.10 | Kotlin stable release and compatibility guide |
| Gradle wrapper | 9.5.0 | highest Gradle version supported by Kotlin 2.4.10 |
| Android Gradle / Android-KMP plugin | 9.1.0 | highest AGP version supported by Kotlin 2.4.10; dedicated KMP library plugin |
| Xcode | 26.4.1 | Kotlin 2.4.x compatibility line is Xcode 26.4; hosted image path is selected explicitly |
| XcodeGen | 2.46.0 | generates the checked-in Xcode project from `apple/project.yml` |
| JDK | 21 | Gradle and Kotlin build runtime; JVM and Android bytecode target 17 |
| Ktor | 3.5.2; the server 3.5.4 | resolved from Maven Central |
| SQLDelight | 2.3.2 | resolved from Maven Central |
| kotlinx-coroutines | 1.11.0 | resolved from Maven Central |
| kotlinx-serialization | 1.11.0 | resolved from Maven Central |
| Compose Multiplatform | 1.11.0 | current stable JetBrains Compose release |
| AndroidX Compose BOM | 2026.06.01 | resolved from Google Maven; pins the Android shell's Compose runtime, foundation, UI, tooling and UI-test artifacts to 1.11.4 and Material 3 to 1.4.0 |
| AndroidX Activity Compose | 1.13.0 | resolved from Google Maven |
| AndroidX Lifecycle Runtime Compose | 2.10.0 | resolved from Google Maven; **not 2.11.0** — that release's AAR metadata declares `minCompileSdk=37`, above this project's pinned compileSdk 36, and fails `checkAarMetadata`. 2.10.0 declares `minCompileSdk=35`, read from the AAR itself rather than inferred. |
| AndroidX Test ext JUnit / runner | 1.3.0 / 1.7.0 | resolved from Google Maven |
| Compose for TV Material | 1.1.0 | coordinate is `androidx.tv:tv-material` |
| Compose for TV Foundation | 1.0.0 | resolved from Google Maven |
| Media3 | 1.11.0 | resolved from Google Maven |
| Android Emulator (Linux CI phone and TV) | 37.2.12 · build 16428233 | exact archived build via the commit-pinned emulator runner; binary version/build verified before proofs; [evidence](evidence/android-emulator-reliability.md) |
| Android compileSdk / targetSdk / minSdk | 36 / 36 / 26 | current stable Android SDK; project support floor remains API 26 |
| macOS / iOS / tvOS deployment | 14.0 / 17.0 / 17.0 | Kotlin framework flags and Xcode targets are checked together in CI |
| Navidrome | 0.63.2 | OCI index `sha256:9012939114fbb1bb641b81cf96dec5ded15f0aafefe8d47a511d7cb919658e40`; Linux amd64 manifest `sha256:38246ebb80d6f7e2724eecab4acafa7b14ec66ae800b2454aa6da4c19f80a9ce`; upstream Darwin arm64 asset `sha256:f621f1b730af93d200d3400e549f60b34dd796d27801ebf9b6ab219df6ac7048` |
| Linux ffmpeg | 6.1.1 | observed inside the pinned Navidrome Linux amd64 image; the image digest pins the full build |
| Darwin ffmpeg | 9.0.2 | built in CI from SHA-256-pinned upstream source: LAME 4.0 `sha256:3df5124d5ad3a98312ffd7ba6a9b36230e4f8a3e66d3ce0f425e336c32d216eb`, Opus 1.6.1 `sha256:6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1`, FFmpeg 9.0.2 `sha256:8c3850283eb25fa026482078a04051e0be17347b09ef81a0849bec15a96e002e` (`tools/conformance-env/pins.json`, `ffmpeg.darwin.sources`); static, autodetection off, system-only linkage verified; see `docs/CONFORMANCE-ENVIRONMENT.md` |

The Darwin and Linux ffmpeg builds deliberately differ. Byte-level transcode assertions belong only
to the Linux reference leg. Darwin uses its pinned build for Darwin-specific transport and loader
behavior, not byte identity.

## CI action pins

| action | pin |
|---|---:|
| `actions/checkout` | 7.0.1 · `3d3c42e5aac5ba805825da76410c181273ba90b1` |
| `actions/setup-java` | 5.7.0 · `b6effb05e454b25005698d916606bdc6ffcbf961` |
| `android-actions/setup-android` | 4.0.1 · `40fd30fb8d7440372e1316f5d1809ec01dcd3699` |
| `gradle/actions/setup-gradle` | 6.3.0 · `9c971963bec38e04b3d30dcc455b5382be2fdbfb` |
| `actions/cache` (restore, save) | 6.1.0 · `55cc8345863c7cc4c66a329aec7e433d2d1c52a9` |

## Hosted CI calibration

The first complete combined `apple-ci` job on the standard GitHub-hosted `macos-26` runner started at
`2026-08-21T06:03:23Z` and completed successfully at `2026-08-21T06:09:41Z`: 378 seconds wall-clock.
The serial job built all five Kotlin/Native Apple frameworks, ran the macOS test, built the macOS,
iOS/iPadOS, and tvOS shells, checked their deployment floors, rejected the exact-version and corpus
negative controls, freshly poured and hashed the checksum-verified Darwin formula closure, ran the
resource-loader canary and measurement, generated the corpus, rendered the config, and asserted the
Darwin conformance preconditions.

The calibrated `apple-ci` timeout is **30 minutes**. Four times the observed combined duration is
25 minutes 12 seconds; 30 minutes is the next five-minute boundary. This leaves 23 minutes 42 seconds
of headroom while still releasing a hosted Apple concurrency slot promptly if the job hangs.
Recalibrate from a representative sample when the serial workload materially changes.
That single-job calibration is historical: `apple-ci` is now two parallel hosted-macOS legs behind a
required aggregator job. Each leg's timeout is 1.5 times that leg's own measured maximum, rounded
up to five minutes, and is re-sized as the legs' history grows. The arithmetic sits where each job
is declared in `.github/workflows/apple-ci.yml` (spec §21.5 rule 5).

Evidence: [GitHub Actions run 32452865876](https://github.com/legitimate-apps/dulcet/actions/runs/32452865876),
job `96684430341`.

## Upgrade policy

Upgrade one matrix component per pull request. Resolve every new coordinate against its primary
artifact index, update the licence audit, and require all affected targets to be green before merge.
Never combine a toolchain bump with feature work. Wrapper upgrades include the official distribution
checksum and wrapper validation.

### Android Emulator updates

`android-emulator` and `android-emulator-build` in the version catalog pin the host engine,
separately from the guest API/system image. `export_toolchain.py` supplies the build ID to both
`core-ci` emulator actions. The pinned runner first installs SDK dependencies, then replaces the
engine from Google's exact `emulator-linux_x64-16428233.zip` archive. It does not resolve a moving
channel for that replacement or fall back when the archive download fails. Before any proof,
`android-system-image verify-booted` executes the SDK binary's `-version` and requires both the
catalog version and build ID; a missing input or SDK update therefore fails visibly instead of
silently changing the engine under test. This verifies identity, not an archive checksum.

Change both catalog entries deliberately when upgrading. Dispatch `core-ci.yml` with
`discover_reps='[1,2,3,4,5,6,7,8,9,10]'` to draw independent fresh-runner samples, inspect every
Discover result and its ten-phase JUnit counts, and run the ordinary phone/TV legs. Preserve failed
samples as evidence. Repetitions have unique artifact names; repetition 1 keeps the normal job
name, artifact and producing-attempt output for the required aggregator. Any failed matrix member
fails the aggregate. Repetitions are measurements, with no retry of an app or proof failure.
