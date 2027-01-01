# Third-party inventory

Audit of every open-source component this project builds on, with name, version, licence and
upstream source. The summary and required attributions are in [`NOTICE.md`](../NOTICE.md).
Licence texts are in [`LICENSES/`](../LICENSES/) and under
`lib/libraw/src/main/assets/third_party/`, `engine/spektra-core/src/main/assets/spektra/icc/`
and `app/src/main/assets/legal/`.

Method: Gradle versions from `app/gradle.lockfile` (`releaseRuntimeClasspath`) and
`gradle/libs.versions.toml`; licences read from each artifact's published POM (parent POMs
followed); native and vendored items from `CMakeLists.txt`, `*.cmake` and the source tree.
All AndroidX test/benchmark artifacts not present in the local Gradle cache are stated per
vendor (Apache-2.0).

## 1. Native libraries and vendored source

| Component | Version | License | Source | In APK? | License file in repo |
|---|---|---|---|---|---|
| LibRaw (with 26 local security patches) | 0.22.2 | LGPL-2.1-only route (upstream offers LGPL-2.1 or CDDL-1.0) | https://www.libraw.org / https://github.com/LibRaw/LibRaw | Yes (`libsfraw.so`, static) | `lib/libraw/src/main/assets/third_party/libraw/{COPYRIGHT,LICENSE.LGPL,LICENSE.CDDL}`, `lib/libraw/compliance/` |
| libjpeg-turbo | 3.1.4 | IJG + BSD-3-Clause + Zlib | https://github.com/libjpeg-turbo/libjpeg-turbo | Yes (static in `libsfraw.so`) | **added:** `lib/libraw/src/main/assets/third_party/libjpeg-turbo/{LICENSE.md,README.ijg}`; source archive `lib/libraw/third_party/libjpeg-turbo-3.1.4.tar.gz` |
| zlib | Android platform | Zlib | https://zlib.net | System library, not redistributed | not required |
| LLVM libc++ (`libc++_shared.so`) | NDK r28.2 | Apache-2.0 WITH LLVM-exception | https://github.com/llvm/llvm-project | Yes (from NDK) | **added:** `LICENSES/Apache-2.0.txt`; exception text: https://llvm.org/LICENSE.txt |
| Vulkan loader / headers | Android platform / NDK | Apache-2.0 | https://github.com/KhronosGroup/Vulkan-Loader | System / compile-time only | `LICENSES/Apache-2.0.txt` |
| Google Highway | 1.4.0 | Apache-2.0 OR BSD-3-Clause | https://github.com/google/highway | No (opt-in `SPK_ENABLE_HIGHWAY`, default OFF) | nothing vendored; SHA-256-pinned release fetched only when enabled |
| Intel oneTBB | toolchain-provided | Apache-2.0 | https://github.com/uxlfoundation/oneTBB | No (opt-in `SPK_USE_TBB`, default OFF) | nothing vendored |
| spektrafilm (engine port, profiles, LUT) | pin `c1d0e44` | GPL-3.0-only | https://github.com/andreavolpato/spektrafilm | Yes | `LICENSE`, `app/src/main/assets/legal/spektrafilm/` |
| spektrafilm OFX (adapted shader `halation_scatter.comp`) | `86476af` | GPL-3.0-only | https://github.com/chaert-s/spektrafilm-ofx | Yes | `LICENSE` |
| colour-science (algorithms followed; test vectors generated with it) | n/a | BSD-3-Clause | https://github.com/colour-science/colour | Reference only | n/a |

## 2. Data files and media

| Item | Origin | License | License / provenance file |
|---|---|---|---|
| `engine/.../spektra/profiles/*.json` (film/paper profiles) | spektrafilm; B&W profiles and Multigrade table by Hanze Qiu | GPL-3.0 | `NOTICE.md`, `docs/ASSETS.md` (**added**) |
| `engine/.../spektra/luts/spectral_upsampling/irradiance_xy_tc.npy` | spektrafilm LUT | GPL-3.0 | `NOTICE.md`, `docs/ASSETS.md` |
| `engine/.../spektra/icc/ellelstone/*.icc` | Elle Stone, 2016 | CC BY-SA 3.0 | `icc/ellelstone/LICENSE-CC-BY-SA-3.0` |
| `engine/.../spektra/icc/saucecontrol/*.icc` | Clinton Ingram, Compact-ICC-Profiles | MIT | `icc/saucecontrol/LICENSE-MIT` |
| `catalog.json`, `presets.json`, `filters/neutral_print_filters.json` | project-authored / derived (see `docs/ASSETS.md`) | GPL-3.0 | `LICENSE` |
| `MaterialSymbols.kt` icon paths | Google Material Symbols | Apache-2.0 | `LICENSES/Apache-2.0.txt` |
| Selfie Multiclass model | Google MediaPipe; downloaded at runtime, not bundled | Apache-2.0 | `NOTICE.md` |
| `values-zh-rCN` translation | q8987308-design fork | GPL-3.0 | `NOTICE.md` |
| `tools/parity/goldens/**`, `engine/.../tests/*.bin` | generated from the spektrafilm / colour-science oracle (test only) | GPL-3.0 / BSD-3-Clause | `tools/parity/README.md`, `tools/upstream/upstream_pin.json` |
| `docs/images/**` (README screenshots: app UI over a RAW photo) | project; **photo rights not recorded** | unconfirmed | see section 5 |
| `gradle/wrapper/gradle-wrapper.jar` | Gradle 9.6.1 | Apache-2.0 | `LICENSES/Apache-2.0.txt` |

## 3. Gradle runtime dependencies (release APK): 180 artifacts

Direct: androidx core-ktx, lifecycle (runtime-ktx, viewmodel-compose, viewmodel-navigation3),
activity-compose, datastore-preferences, exifinterface, Compose (BOM 2026.09.00: ui, graphics,
tooling-preview, material3 1.5.0-rc01), navigation3 (runtime, ui), window (+ window-core),
material3-adaptive (+ layout), core-splashscreen, profileinstaller, LiteRT 2.3.0, Haze 2.2.0, ZXing Core 3.5.3.
Everything else is transitive. Licence column is normalised from the POM text
("The Apache Software License, Version 2.0" and variants = Apache-2.0).

| Artifact | Version | License | Source |
|---|---|---|---|
| `androidx.activity:activity-compose` | 1.13.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.activity:activity-ktx` | 1.13.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.activity:activity` | 1.13.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.annotation:annotation-experimental` | 1.5.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.annotation:annotation-jvm` | 1.10.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.annotation:annotation` | 1.10.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.arch.core:core-common` | 2.2.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.arch.core:core-runtime` | 2.2.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.autofill:autofill` | 1.0.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.collection:collection-jvm` | 1.6.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.collection:collection-ktx` | 1.6.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.collection:collection` | 1.6.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.animation:animation-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.animation:animation-core-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.animation:animation-core` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.animation:animation` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.foundation:foundation-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.foundation:foundation-layout-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.foundation:foundation-layout` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.foundation:foundation` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.material3.adaptive:adaptive-android` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.material3.adaptive:adaptive-layout-android` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.material3.adaptive:adaptive-layout` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.material3.adaptive:adaptive` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.material3:material3-android` | 1.5.0-rc01 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.material3:material3-ripple-android` | 1.5.0-rc01 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.material3:material3-ripple` | 1.5.0-rc01 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.material3:material3` | 1.5.0-rc01 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.material:material-ripple-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.material:material-ripple` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.runtime:runtime-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.runtime:runtime-annotation-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.runtime:runtime-annotation` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.runtime:runtime-retain-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.runtime:runtime-retain` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.runtime:runtime-saveable-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.runtime:runtime-saveable` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.runtime:runtime` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-geometry-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-geometry` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-graphics-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-graphics` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-text-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-text` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-tooling-preview-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-tooling-preview` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-unit-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-unit` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-util-android` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui-util` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose.ui:ui` | 1.12.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.compose:compose-bom` | 2026.09.00 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.concurrent:concurrent-futures` | 1.1.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.core:core-ktx` | 1.19.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.core:core-splashscreen` | 1.0.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.core:core-viewtree` | 1.0.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.core:core` | 1.19.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.customview:customview-poolingcontainer` | 1.0.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-android` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-core-android` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-core-okio-jvm` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-core-okio` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-core` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-preferences-android` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-preferences-core-android` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-preferences-core` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-preferences-external-protobuf` | 1.3.0 | BSD-3-Clause | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-preferences-proto` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore-preferences` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.datastore:datastore` | 1.3.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.emoji2:emoji2` | 1.4.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.exifinterface:exifinterface` | 1.3.7 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.graphics:graphics-path` | 1.0.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.graphics:graphics-shapes-android` | 1.0.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.graphics:graphics-shapes` | 1.0.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.interpolator:interpolator` | 1.0.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-common-java8` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-common-jvm` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-common` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-livedata-core` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-process` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-runtime-android` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-runtime-compose-android` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-runtime-compose` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-runtime-ktx-android` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-runtime-ktx` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-runtime` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-viewmodel-android` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-viewmodel-compose-android` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-viewmodel-compose` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-viewmodel-ktx` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-viewmodel-navigation3-android` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-viewmodel-navigation3` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-viewmodel-savedstate-android` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-viewmodel-savedstate` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.lifecycle:lifecycle-viewmodel` | 2.11.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.navigation3:navigation3-runtime-android` | 1.2.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.navigation3:navigation3-runtime` | 1.2.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.navigation3:navigation3-ui-android` | 1.2.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.navigation3:navigation3-ui` | 1.2.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.navigationevent:navigationevent-android` | 1.1.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.navigationevent:navigationevent-compose-android` | 1.1.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.navigationevent:navigationevent-compose` | 1.1.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.navigationevent:navigationevent` | 1.1.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.profileinstaller:profileinstaller` | 1.4.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.savedstate:savedstate-android` | 1.4.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.savedstate:savedstate-compose-android` | 1.4.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.savedstate:savedstate-compose` | 1.4.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.savedstate:savedstate-ktx` | 1.4.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.savedstate:savedstate` | 1.4.0 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.startup:startup-runtime` | 1.1.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.tracing:tracing-android` | 2.0.5 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.tracing:tracing-ktx` | 2.0.5 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.tracing:tracing` | 2.0.5 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.versionedparcelable:versionedparcelable` | 1.1.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.window:window-core-android` | 1.5.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.window:window-core` | 1.5.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `androidx.window:window` | 1.5.1 | Apache-2.0 | https://maven.google.com/ (AOSP: https://android.googlesource.com/platform/frameworks/support) |
| `com.google.ai.edge.litert:litert-api` | 2.3.0 | Apache-2.0 | https://github.com/google-ai-edge/LiteRT |
| `com.google.ai.edge.litert:litert` | 2.3.0 | Apache-2.0 | https://github.com/google-ai-edge/LiteRT |
| `com.google.errorprone:error_prone_annotations` | 2.41.0 | Apache-2.0 | https://github.com/google/error-prone |
| `com.google.guava:failureaccess` | 1.0.3 | Apache-2.0 | https://github.com/google/guava |
| `com.google.guava:guava` | 33.5.0-android | Apache-2.0 | https://github.com/google/guava |
| `com.google.guava:listenablefuture` | 9999.0-empty-to-avoid-conflict-with-guava | Apache-2.0 | https://github.com/google/guava |
| `com.google.j2objc:j2objc-annotations` | 3.1 | Apache-2.0 | https://github.com/google/j2objc |
| `com.google.zxing:core` | 3.5.3 | Apache-2.0 | https://github.com/zxing/zxing |
| `com.squareup.okio:okio-jvm` | 3.17.0 | Apache-2.0 | https://github.com/square/okio |
| `com.squareup.okio:okio` | 3.17.0 | Apache-2.0 | https://github.com/square/okio |
| `dev.chrisbanes.haze:haze-android` | 2.2.0 | Apache-2.0 | https://github.com/chrisbanes/haze |
| `dev.chrisbanes.haze:haze-glass-android` | 2.2.0 | Apache-2.0 | https://github.com/chrisbanes/haze |
| `dev.chrisbanes.haze:haze-glass` | 2.2.0 | Apache-2.0 | https://github.com/chrisbanes/haze |
| `dev.chrisbanes.haze:haze-utils-android` | 2.2.0 | Apache-2.0 | https://github.com/chrisbanes/haze |
| `dev.chrisbanes.haze:haze-utils` | 2.2.0 | Apache-2.0 | https://github.com/chrisbanes/haze |
| `dev.chrisbanes.haze:haze` | 2.2.0 | Apache-2.0 | https://github.com/chrisbanes/haze |
| `org.jetbrains.androidx.lifecycle:lifecycle-common-jvm` | 2.11.0 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.androidx.lifecycle:lifecycle-common` | 2.11.0 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.androidx.lifecycle:lifecycle-runtime-android` | 2.11.0 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose-android` | 2.11.0 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose` | 2.11.0 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.androidx.lifecycle:lifecycle-runtime` | 2.11.0 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.androidx.savedstate:savedstate-compose` | 1.3.6 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.androidx.savedstate:savedstate` | 1.3.6 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.animation:animation-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.animation:animation-core-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.animation:animation-core` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.animation:animation` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.foundation:foundation-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.foundation:foundation-layout-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.foundation:foundation-layout` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.foundation:foundation` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.runtime:runtime-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.runtime:runtime-saveable-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.runtime:runtime-saveable` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.runtime:runtime` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-geometry-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-geometry` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-graphics-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-graphics` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-text-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-text` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-unit-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-unit` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-util-android` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui-util` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.compose.ui:ui` | 1.12.2 | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.21 | Apache-2.0 | https://github.com/JetBrains/kotlin |
| `org.jetbrains.kotlinx:atomicfu-jvm` | 0.28.0 | Apache-2.0 | https://github.com/Kotlin/kotlinx-atomicfu |
| `org.jetbrains.kotlinx:atomicfu` | 0.28.0 | Apache-2.0 | https://github.com/Kotlin/kotlinx-atomicfu |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.9.0 | Apache-2.0 | https://github.com/Kotlin/kotlinx.coroutines |
| `org.jetbrains.kotlinx:kotlinx-coroutines-bom` | 1.9.0 | Apache-2.0 | https://github.com/Kotlin/kotlinx.coroutines |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.9.0 | Apache-2.0 | https://github.com/Kotlin/kotlinx.coroutines |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core` | 1.9.0 | Apache-2.0 | https://github.com/Kotlin/kotlinx.coroutines |
| `org.jetbrains.kotlinx:kotlinx-coroutines-guava` | 1.9.0 | Apache-2.0 | https://github.com/Kotlin/kotlinx.coroutines |
| `org.jetbrains.kotlinx:kotlinx-serialization-bom` | 1.7.3 | Apache-2.0 | https://github.com/Kotlin/kotlinx.serialization |
| `org.jetbrains.kotlinx:kotlinx-serialization-core-jvm` | 1.7.3 | Apache-2.0 | https://github.com/Kotlin/kotlinx.serialization |
| `org.jetbrains.kotlinx:kotlinx-serialization-core` | 1.7.3 | Apache-2.0 | https://github.com/Kotlin/kotlinx.serialization |
| `org.jetbrains:annotations` | 23.0.0 | Apache-2.0 | https://github.com/JetBrains/java-annotations |
| `org.jspecify:jspecify` | 1.0.0 | Apache-2.0 | https://github.com/jspecify/jspecify |

## 4. Test, benchmark and build tooling (not shipped)

| Artifact | Version | License | Source |
|---|---|---|---|
| junit:junit | 4.13.2 | EPL-1.0 | https://github.com/junit-team/junit4 |
| org.hamcrest:hamcrest-core/library/integration | 1.3 | BSD-3-Clause | https://github.com/hamcrest/JavaHamcrest |
| org.robolectric:robolectric | 4.17 | MIT | https://github.com/robolectric/robolectric |
| org.json:json | 20231013 | Public Domain (per POM) | https://github.com/stleary/JSON-java |
| androidx.compose.ui:ui-test*, androidx.test.ext:junit, uiautomator, benchmark-macro-junit4 | see `libs.versions.toml` | Apache-2.0 | https://maven.google.com/ |
| com.android.tools.screenshot:screenshot-validation-api | 0.0.1-alpha16 | Apache-2.0 | https://maven.google.com/ |
| io.coil-kt.coil3:coil-core (compileOnly, `lib/libraw`) | 3.0.4 | Apache-2.0 | https://github.com/coil-kt/coil |
| Android Gradle Plugin | 9.5.0 | Apache-2.0 | https://developer.android.com/build |
| Gradle | 9.6.1 | Apache-2.0 | https://gradle.org |

## 5. Gaps found by this audit

Fixed in this change:

- Gradle runtime dependencies (AndroidX, Compose, Kotlin, kotlinx, Okio, Guava, Haze, LiteRT,
  ...) were absent from `NOTICE.md`: added.
- libc++ (`libc++_shared.so`), zlib, Highway, oneTBB, the Gradle wrapper and the test tooling
  were undocumented: added.
- No Apache-2.0 licence text in the repository: added `LICENSES/Apache-2.0.txt`.
- libjpeg-turbo's `LICENSE.md` / `README.ijg` existed only inside a tarball: extracted next to
  the other bundled licences, so they are packaged in the APK.
- `NOTICE.md` points to `docs/ASSETS.md`, which did not exist: created.
- The SHA-256 of the APK-embedded `NOTICE.md`, pinned in `.github/workflows/ci.yml` and
  `release.yml`, was updated to match.

Still open (need the owner; not changed):

- `docs/research/spektrafilm-ofx-port.md` (cited by `NOTICE.md`) and
  `docs/research/highway-vendoring.md` (cited by the engine `CMakeLists.txt`) are not in the
  repository.
- The licence and rights of the RAW photo shown in `docs/images/**` are not recorded.
- The origin of `catalog.json`, `presets.json` and `neutral_print_filters.json` is not
  documented upstream; confirm and update `docs/ASSETS.md`.
- The LLVM-exception text and the zlib licence are referenced by URL, not shipped.
- `app/gradle.lockfile` does not cover `lib/*` module dependencies; `coil-core` is only
  `compileOnly` and is not in the APK.
