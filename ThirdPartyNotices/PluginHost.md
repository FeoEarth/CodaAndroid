# Plugin host for Android

The version 1 API is based on the [Coda 0.1.6 SDK and host](https://github.com/Wow-CaiCai/Coda/tree/575e3643f752dd57f2a50dbded71237a168fd890), under AGPL-3.0. The Android bridge uses the [QuickJS wrapper](QuickJS.md).

The Ed25519 verifier uses [Bouncy Castle Java 1.80](https://github.com/bcgit/bc-java/tree/r1rv80), distributed under the [Bouncy Castle license](BouncyCastle-LICENSE). The WebView profile interface uses [AndroidX WebKit](https://developer.android.com/jetpack/androidx/releases/webkit), distributed under the Apache License 2.0.

Compatibility tests may read separately supplied [Coda plugins](https://github.com/GJY1026/coda-plugins/tree/45e6acd2a25d8a9ab4391cf61b1f797aa49a1665). Neither the application nor its test sources bundle these packages.
