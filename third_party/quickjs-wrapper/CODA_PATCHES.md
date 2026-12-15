# Coda patches on quickjs-wrapper 2.4.0

The wrapper is derived from tag 2.4.0 at `d561f7b99a09bbf9ff5017a4152eca5359eccfa3`. The interpreter is the official QuickJS 2026-06-04 distribution. The previous submodule at `c46516996da53eaf2f9aca516264870e25719d76` contained QuickJS 2024-02-14. The [PIN](PIN) file records the current upstream archive and digest. Imported engine sources are unchanged.

- Both CMake targets build the same core with dtoa and native BigInt support. The old libbf, CONFIG_BIGNUM, module loader, binary bytecode interface and stdout/stderr redirection are removed.
- The Java API owns one runtime and context on a single thread. A Java monitor serializes cross-thread interruption with idempotent destruction. Interruption only sets an atomic flag. Deadlines use the monotonic clock.
- The bridge retains the dispatcher in QuickJS. Only bounded primitive strings pass to Java, and JNI callback references are scoped to the current invocation. The wrapper exposes no Java classes, object pointers, file or module APIs to scripts.
- LX retains its 16 MiB heap limit. Coda v1 contexts opt into a 96 MiB heap limit to accommodate binary response and codec buffers, expose only the private call primitive to their own prelude, and reject bridge frames over 24 MiB. Both use a 512 KiB stack limit. Blocking Atomics waits are disabled. Each entry drains at most 20,000 pending jobs. The rejection tracker holds at most 256 promise/reason pairs and removes handled rejections by identity.
- The Android loader is lazy. JVM tests supply the host shared library through `coda.quickjs.library`. The application binds to separate non-exported isolated services for LX and Coda v1 plugins.
