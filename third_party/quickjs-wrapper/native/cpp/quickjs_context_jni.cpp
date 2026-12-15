// Coda isolated script fork of quickjs-wrapper. See CODA_PATCHES.md and LICENSE.
#include <jni.h>
#include <atomic>
#include <cstring>
#include <ctime>
#include <memory>
#include <string>
#include "quickjs.h"
#include "quickjs_extend_libraries.h"

namespace {
constexpr unsigned MAX_JOBS = 20000;
constexpr unsigned MAX_REJECTIONS = 256;
constexpr size_t MAX_DETAIL = 12000;
struct Rejection { JSValue promise, reason; };

struct Engine {
    JSRuntime *rt = JS_NewRuntime();
    JSContext *ctx = nullptr;
    JSValue dispatch = JS_UNDEFINED;
    std::atomic<bool> cancelled{false};
    int64_t deadline = INT64_MAX;
    Rejection rejected[MAX_REJECTIONS];
    unsigned count = 0;
    bool overflow = false;
    bool plugin = false;
    jmethodID invoke = nullptr;
    // Borrowed only for the duration of nativeRun.
    JNIEnv *env = nullptr;
    jobject receiver = nullptr;

    void clearRejections() {
        while (count) {
            auto item = rejected[--count];
            JS_FreeValue(ctx, item.promise);
            JS_FreeValue(ctx, item.reason);
        }
        overflow = false;
    }

    ~Engine() {
        if (rt) JS_SetHostPromiseRejectionTracker(rt, nullptr, nullptr);
        if (ctx) {
            clearRejections();
            JS_FreeValue(ctx, dispatch);
            JS_FreeContext(ctx);
        }
        if (rt) JS_FreeRuntime(rt);
    }
};

int interrupted(JSRuntime *, void *opaque) {
    auto *engine = static_cast<Engine *>(opaque);
    if (engine->cancelled.load(std::memory_order_relaxed)) return 1;
    timespec t{};
    clock_gettime(CLOCK_MONOTONIC, &t);
    return int64_t(t.tv_sec) * 1000000000 + t.tv_nsec >= engine->deadline;
}

void rejection(JSContext *ctx, JSValueConst promise, JSValueConst reason, JS_BOOL handled, void *opaque) {
    auto *engine = static_cast<Engine *>(opaque);
    if (!handled) {
        if (engine->count == MAX_REJECTIONS) {
            engine->overflow = true;
            return;
        }
        engine->rejected[engine->count++] = {JS_DupValue(ctx, promise), JS_DupValue(ctx, reason)};
        return;
    }
    for (unsigned i = 0; i < engine->count; ++i) {
        auto &item = engine->rejected[i];
        if (JS_VALUE_GET_PTR(item.promise) != JS_VALUE_GET_PTR(promise)) continue;
        JS_FreeValue(ctx, item.promise);
        JS_FreeValue(ctx, item.reason);
        item = engine->rejected[--engine->count];
        break;
    }
}

// QuickJS CESU-8 matches JNI modified UTF-8 except for embedded NUL.
std::string text(JSContext *ctx, JSValueConst value, size_t limit) {
    size_t n = 0;
    const char *s = JS_ToCStringLen2(ctx, &n, value, true);
    if (!s) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        return {};
    }
    if (n > limit) {
        n = limit;
        while (n && (s[n] & 0xc0) == 0x80) --n;
    }
    std::string result;
    size_t start = 0;
    while (start < n) {
        const char *zero = static_cast<const char *>(memchr(s + start, 0, n - start));
        if (!zero) break;
        result.append(s + start, zero - (s + start));
        result.append("\xc0\x80", 2);
        start = zero - s + 1;
    }
    result.append(s + start, n - start);
    JS_FreeCString(ctx, s);
    return result;
}

std::string describe(JSContext *ctx, JSValueConst value) {
    if (JS_IsError(ctx, value)) {
        auto result = text(ctx, value, MAX_DETAIL);
        JSValue stack = JS_GetPropertyStr(ctx, value, "stack");
        if (JS_IsException(stack)) JS_FreeValue(ctx, JS_GetException(ctx));
        else if (JS_IsString(stack)) result += "\n" + text(ctx, stack, MAX_DETAIL);
        JS_FreeValue(ctx, stack);
        return result;
    }
    if (JS_IsObject(value)) {
        JSValue json = JS_JSONStringify(ctx, value, JS_UNDEFINED, JS_UNDEFINED);
        if (JS_IsException(json)) JS_FreeValue(ctx, JS_GetException(ctx));
        else if (JS_IsString(json)) {
            auto result = text(ctx, json, MAX_DETAIL);
            JS_FreeValue(ctx, json);
            return result;
        }
        JS_FreeValue(ctx, json);
    }
    return text(ctx, value, MAX_DETAIL);
}

void fail(JNIEnv *env, const std::string &message) {
    if (env->ExceptionCheck()) return;
    auto cls = env->FindClass("com/whl/quickjs/wrapper/QuickJSException");
    if (cls) env->ThrowNew(cls, message.empty() ? "QuickJS execution failed" : message.c_str());
}

const char *const methods[] = {"touch", "call", "setTimeout", "md5", "aesEncrypt", "rsaEncrypt", "console"};

JSValue bridge(JSContext *ctx, JSValueConst, int argc, JSValueConst *argv, int magic) {
    auto *engine = static_cast<Engine *>(JS_GetContextOpaque(ctx));
    JNIEnv *env = engine->env;
    if (!env || env->ExceptionCheck() || interrupted(engine->rt, engine))
        return JS_ThrowInternalError(ctx, "interrupted");
    if (env->PushLocalFrame(8) < 0) return JS_ThrowOutOfMemory(ctx);
    jstring args[4]{};
    JSValue answer = JS_UNDEFINED;
    auto op = env->NewStringUTF(methods[magic]);
    for (int i = 0; i < argc && i < 4 && !env->ExceptionCheck(); ++i) {
        // The prelude supplies only primitive arguments. Never coerce arbitrary objects here.
        if (JS_IsString(argv[i]) || JS_IsNumber(argv[i])) {
            constexpr size_t MAX_FRAME = 24 * 1048576;
            auto input = text(ctx, argv[i], engine->plugin ? MAX_FRAME + 4 : 3 * 1048576);
            if (engine->plugin && input.size() > MAX_FRAME) {
                env->PopLocalFrame(nullptr);
                return JS_ThrowRangeError(ctx, "plugin bridge frame too large");
            }
            args[i] = env->NewStringUTF(input.c_str());
        }
    }
    if (!env->ExceptionCheck()) {
        auto result = static_cast<jstring>(env->CallObjectMethod(engine->receiver, engine->invoke,
            op, args[0], args[1], args[2], args[3]));
        if (!env->ExceptionCheck() && result) {
            // LX returns ASCII. Plugin JSON escapes NUL and surrogate pairs before JNI.
            const char *s = env->GetStringUTFChars(result, nullptr);
            if (s) {
                answer = JS_NewString(ctx, s);
                env->ReleaseStringUTFChars(result, s);
            }
        }
    }
    env->PopLocalFrame(nullptr);
    if (env->ExceptionCheck()) {
        engine->cancelled.store(true);
        return JS_ThrowInternalError(ctx, "bridge failure");
    }
    return answer;
}

bool install(JSContext *ctx, bool plugin) {
    JSValue host = JS_NewObject(ctx);
    if (JS_IsException(host)) return false;
    for (unsigned i = 0; i < sizeof(methods) / sizeof(*methods); ++i) {
        if (plugin && strcmp(methods[i], "call") != 0) continue;
        JSValue method = JS_NewCFunctionMagic(ctx, bridge, methods[i], 0, JS_CFUNC_generic_magic, i);
        if (JS_IsException(method) || JS_SetPropertyStr(ctx, host, methods[i], method) < 0) {
            JS_FreeValue(ctx, host);
            return false;
        }
    }
    JSValue global = JS_GetGlobalObject(ctx);
    int result = JS_SetPropertyStr(ctx, global, "__coda_host__", host);
    JS_FreeValue(ctx, global);
    return result >= 0;
}

// name and key are controlled by the host. Script text and JSON use standard UTF-8.
struct Chars {
    JNIEnv *env;
    jstring value;
    const char *data;
    Chars(JNIEnv *env, jstring value) : env(env), value(value),
        data(value ? env->GetStringUTFChars(value, nullptr) : nullptr) {}
    ~Chars() { if (data) env->ReleaseStringUTFChars(value, data); }
};

JSValue run(Engine *e, const char *key, const char *name, const char *data, size_t size, jbyteArray source) {
    auto *ctx = e->ctx;
    if (!key) return JS_Eval(ctx, data, size, name, JS_EVAL_TYPE_GLOBAL);
    const bool setup = source != nullptr;
    JSValue fn = JS_DupValue(ctx, e->dispatch);
    JSValue args[3] = {JS_NewString(ctx, key), JS_UNDEFINED, JS_UNDEFINED};
    JSValue result = JS_EXCEPTION;
    if (JS_IsException(args[0])) goto done;
    if (setup) {
        JS_FreeValue(ctx, fn);
        JSValue global = JS_GetGlobalObject(ctx);
        fn = JS_GetPropertyStr(ctx, global, "__coda_setup__");
        JS_FreeValue(ctx, global);
        if (JS_IsException(fn)) goto done;
        args[1] = JS_ParseJSON(ctx, data, size, "lx-info.json");
        if (JS_IsException(args[1])) goto done;
        JNIEnv *env = e->env;
        jsize n = env->GetArrayLength(source);
        jbyte *bytes = env->GetByteArrayElements(source, nullptr);
        if (!bytes) goto done;
        JSValue raw = JS_NewStringLen(ctx, reinterpret_cast<char *>(bytes), n);
        env->ReleaseByteArrayElements(source, bytes, JNI_ABORT);
        if (JS_IsException(raw) || JS_SetPropertyStr(ctx, args[1], "rawScript", raw) < 0) goto done;
    } else {
        args[1] = JS_NewString(ctx, name);
        if (JS_IsException(args[1])) goto done;
        args[2] = JS_NewStringLen(ctx, data, size);
        if (JS_IsException(args[2])) goto done;
    }
    result = JS_Call(ctx, fn, JS_UNDEFINED, setup ? 2 : 3, args);
    if (setup && !JS_IsException(result)) {
        if (!JS_IsFunction(ctx, result)) {
            JS_FreeValue(ctx, result);
            result = JS_ThrowInternalError(ctx, "missing LX dispatcher");
        } else {
            JS_FreeValue(ctx, e->dispatch);
            e->dispatch = JS_DupValue(ctx, result);
        }
    }
done:
    JS_FreeValue(ctx, fn);
    for (auto arg : args) JS_FreeValue(ctx, arg);
    return result;
}

jstring finish(Engine *e, JSValueConst result) {
    auto *ctx = e->ctx;
    auto *env = e->env;
    if (env->ExceptionCheck()) return nullptr;
    bool error = JS_IsException(result);
    for (unsigned jobs = 0; !error && JS_IsJobPending(e->rt); ++jobs) {
        if (interrupted(e->rt, e) || jobs >= MAX_JOBS || e->overflow) {
            fail(env, interrupted(e->rt, e) ? "interrupted" : "microtask budget exceeded");
            return nullptr;
        }
        JSContext *job = nullptr;
        error = JS_ExecutePendingJob(e->rt, &job) < 0;
        if (env->ExceptionCheck()) return nullptr;
    }
    if (error) {
        JSValue exception = JS_GetException(ctx);
        auto detail = describe(ctx, exception);
        JS_FreeValue(ctx, exception);
        fail(env, detail);
    } else if (e->overflow) {
        fail(env, "microtask budget exceeded");
    } else if (e->count) {
        JSValue reason = JS_DupValue(ctx, e->rejected[0].reason);
        auto detail = describe(ctx, reason);
        JS_FreeValue(ctx, reason);
        fail(env, "UnhandledPromiseRejectionException: " + detail);
    } else if (!JS_IsObject(result) && !JS_IsUndefined(result)) {
        return env->NewStringUTF(text(ctx, result, MAX_DETAIL).c_str());
    }
    return nullptr;
}
} // namespace

#define JNI_METHOD(name) Java_com_whl_quickjs_wrapper_QuickJSContext_##name
extern "C" {
JNIEXPORT jlong JNICALL JNI_METHOD(nativeCreate)(JNIEnv *env, jobject thiz, jboolean plugin) {
    std::unique_ptr<Engine> e(new(std::nothrow) Engine);
    if (!e || !e->rt) return 0;
    e->plugin = plugin;
    JS_SetMemoryLimit(e->rt, (plugin ? 96 : 16) * 1024 * 1024);
    JS_SetMaxStackSize(e->rt, 512 * 1024);
    JS_SetCanBlock(e->rt, false);
    JS_SetInterruptHandler(e->rt, interrupted, e.get());
    JS_SetHostPromiseRejectionTracker(e->rt, rejection, e.get());
    e->ctx = JS_NewContext(e->rt);
    if (!e->ctx) return 0;
    JS_SetContextOpaque(e->ctx, e.get());
    e->invoke = env->GetMethodID(env->GetObjectClass(thiz), "invoke",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    if (!e->invoke || !install(e->ctx, e->plugin)) return 0;
    if (!e->plugin) loadExtendLibraries(e->ctx);
    if (JS_HasException(e->ctx)) return 0;
    return reinterpret_cast<jlong>(e.release());
}

JNIEXPORT jstring JNICALL JNI_METHOD(nativeRun)(JNIEnv *env, jobject thiz, jlong handle,
        jstring key, jstring action, jbyteArray data, jbyteArray source) {
    auto *e = reinterpret_cast<Engine *>(handle);
    if (interrupted(e->rt, e)) { fail(env, "interrupted"); return nullptr; }
    Chars name(env, action);
    if (!name.data) return nullptr;
    Chars secret(env, key);
    if (key && !secret.data) return nullptr;
    size_t n = env->GetArrayLength(data);
    // JS_Eval and JS_ParseJSON require a trailing NUL. Never pin Java arrays across JS calls.
    std::unique_ptr<char[]> bytes(new(std::nothrow) char[n + 1]);
    if (!bytes) { fail(env, "out of memory"); return nullptr; }
    env->GetByteArrayRegion(data, 0, n, reinterpret_cast<jbyte *>(bytes.get()));
    if (env->ExceptionCheck()) return nullptr;
    bytes[n] = 0;
    e->env = env;
    e->receiver = thiz;
    JSValue result = run(e, secret.data, name.data, bytes.get(), n, source);
    jstring value = finish(e, result);
    JS_FreeValue(e->ctx, result);
    e->clearRejections();
    e->env = nullptr;
    e->receiver = nullptr;
    return value;
}

JNIEXPORT void JNICALL JNI_METHOD(nativeDeadline)(JNIEnv *, jclass, jlong handle, jlong ns) {
    reinterpret_cast<Engine *>(handle)->deadline = ns;
}
JNIEXPORT void JNICALL JNI_METHOD(nativeInterrupt)(JNIEnv *, jclass, jlong handle) {
    reinterpret_cast<Engine *>(handle)->cancelled.store(true);
}
JNIEXPORT void JNICALL JNI_METHOD(nativeLimit)(JNIEnv *, jclass, jlong handle, jint bytes) {
    JS_SetMemoryLimit(reinterpret_cast<Engine *>(handle)->rt, bytes);
}
JNIEXPORT jlong JNICALL JNI_METHOD(nativeMemory)(JNIEnv *, jclass, jlong handle) {
    JSMemoryUsage stats{};
    JS_ComputeMemoryUsage(reinterpret_cast<Engine *>(handle)->rt, &stats);
    return stats.memory_used_size;
}
JNIEXPORT void JNICALL JNI_METHOD(nativeDestroy)(JNIEnv *, jclass, jlong handle) {
    delete reinterpret_cast<Engine *>(handle);
}
}
