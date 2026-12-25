# QuickJS and quickjs-wrapper

Coda Android runs LX scripts and Coda v1 plugins with the [QuickJS 2026-06-04 release](https://bellard.org/quickjs/quickjs-2026-06-04.tar.xz) by Fabrice Bellard and Charlie Gordon (with targeted upstream security patches recorded in [CODA_PATCHES.md](../third_party/quickjs-wrapper/CODA_PATCHES.md)). The base source archive has SHA-256 `b376e839b322978313d929fd20663b11ba58b75df5a46c126dd19ea2fa70ad2a`. The [vendored files](../third_party/quickjs-wrapper/native/quickjs) include the interpreter, the regular expression and Unicode engines, dtoa, utility code, headers, release metadata and license. Coda does not link the QuickJS libc helpers or command line tools.

The Android loader, Date and console helpers, and JNI integration derive from [HarlonWang/quickjs-wrapper 2.4.0](https://github.com/HarlonWang/quickjs-wrapper/tree/d561f7b99a09bbf9ff5017a4152eca5359eccfa3). Coda maintains a restricted fork for isolated script contexts. See the [change record](../third_party/quickjs-wrapper/CODA_PATCHES.md) and [version pins](../third_party/quickjs-wrapper/PIN).

The APK includes the [QuickJS MIT license](../app/src/main/resources/META-INF/Coda/QuickJS-LICENSE.txt) and the [wrapper Apache 2.0 license](../app/src/main/resources/META-INF/Coda/quickjs-wrapper-LICENSE.txt) under `META-INF/Coda`.
