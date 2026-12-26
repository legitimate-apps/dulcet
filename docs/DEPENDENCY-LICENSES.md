# Dependency licence audit

The core's production dependencies, Kotlin test dependency, and build plugins are checked by
`./gradlew :core:licensee`; that task is part of `core-ci` and rejects licences outside the explicit
allowlist. Ktor's JVM engine brings in SLF4J's MIT-licensed API. SLF4J publishes the modern OSI MIT
URL rather than an SPDX identifier, so the audit admits that exact URL instead of a broad dependency
exception.

The version catalog also reserves the reviewed Phase 1 coordinates below. Reserving a version is not
the same as shipping it. Each becomes part of the generated transitive report when first declared by a
source set.

| dependency or tool | pin | licence | disposition |
|---|---:|---|---|
| Kotlin Gradle plugin and standard library | 2.4.10 | Apache-2.0 | build and scaffold runtime |
| Android Gradle / Android-KMP plugin | 9.1.0 | Apache-2.0 | build only |
| Licensee Gradle plugin | 1.14.1 | Apache-2.0 | build audit only |
| Ktor core / CIO / Darwin | 3.5.2 | Apache-2.0 | account connection transport |
| Ktor server core / CIO | 3.5.4 | Apache-2.0 | Dulcet Server's HTTP |
| SLF4J API (transitive from Ktor CIO) | 2.0.18 | MIT | JVM/Android logging facade; no backend configured by core |
| SQLDelight | 2.3.2 | Apache-2.0 | reserved, not declared |
| kotlinx-coroutines | 1.11.0 | Apache-2.0 | core runtime and conformance tests |
| kotlinx-serialization | 1.11.0 | Apache-2.0 | OpenSubsonic JSON envelopes |
| Compose Multiplatform | 1.11.0 | Apache-2.0 | reserved, not declared |
| Compose for TV Material / Foundation | 1.1.0 / 1.0.0 | Apache-2.0 | reserved, not declared |
| Media3 | 1.11.0 | Apache-2.0 | reserved, not declared |
| Navidrome reference server | 0.63.2 | GPL-3.0 | CI service only; not linked, copied, or distributed in Dulcet |
| Linux ffmpeg in Navidrome image | 6.1.1 | GPL-3.0-or-later build | CI tool only; not linked, copied, or distributed in Dulcet |
| Darwin ffmpeg built from source with LAME and Opus | 9.0.2 | LGPL-2.1-or-later build (no `--enable-gpl`); LAME LGPL-2.0-or-later, Opus BSD-3-Clause | CI tool only; not linked, copied, or distributed in Dulcet |
| checkout / setup-java / setup-android / setup-gradle Actions | 7.0.1 / 5.7.0 / 4.0.1 / 6.3.0 | MIT | CI automation only |

The GPL-licensed server and transcoder are separate test processes. No GPL code is incorporated into
the Apache-2.0 application or its distributed binaries. Generated reports are build evidence and are
not committed because they include platform-specific resolution details.
