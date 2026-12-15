// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real host QuickJS, JNI and protocol, with a JVM-only transport. Never contacts external hosts. */
class CodaRuntimeTest {
    private val prelude = File("src/main/assets/coda-host.js").readBytes()

    internal inner class Fixture(val directory: File) : CodaBridge, AutoCloseable {
        val manifest = PluginManifest.parse(JSONObject(directory.resolve("plugin.json").readText()))
        val id = manifest.sources.first().id
        private val owner = ScheduledThreadPoolExecutor(1)
        private val timers = mutableMapOf<Int, ScheduledFuture<*>>()
        val storage = ConcurrentHashMap<String, Any>()
        val changes = AtomicInteger()
        val requests = AtomicInteger()
        override val deviceId = "test-device"
        var response = "{}"
        var route: ((String, JSONArray) -> JSONObject)? = null
        var production: PluginNetwork? = null
        var page: ((JSONArray) -> Any?)? = null
        var description: JSONObject? = null
        var onRequest: ((String) -> Unit)? = null
        var onAsync: ((String?, String?) -> Unit)? = null
        var budget = 3_000L
        private val worker = owner.submit<CodaWorker> { CodaWorker(prelude, ::timer, ::request) }.get()
        val calls = CodaCalls(manifest, this, ::send) {}

        override fun changed(source: String) { changes.incrementAndGet() }

        override fun callAsync(capability: String?, member: String?, method: String, args: JSONArray,
                               progress: (Long, Long) -> Unit): Any? {
            onAsync?.invoke(capability, member)
            return call(method, args, progress)
        }

        override fun call(method: String, args: JSONArray, progress: (Long, Long) -> Unit): Any? {
            production?.let { network ->
                return when (method.substringBefore('.')) {
                    "ui" -> {
                        require(method == "ui.webSession")
                        requireNotNull(page)(args)
                    }
                    "cookies" -> network.call(method, args, progress)
                    "storage", "secrets" -> network.access.stored(method, args)
                    "net" -> requireNotNull(route)(method, args)
                    "log" -> null
                    else -> throw PluginFailure("permission-denied", "非联网测试调用")
                }
            }
            return fixtureCall(method, args, progress)
        }

        private fun fixtureCall(method: String, args: JSONArray, progress: (Long, Long) -> Unit): Any? = when (method) {
            "ui.page", "ui.webSession" -> requireNotNull(page)(args)
            "storage.get" -> storage[args.getString(0)]
            "storage.set" -> if (args.isNull(1)) storage.remove(args.getString(0))
                else storage.put(args.getString(0), JSONTokener(args.getString(1)).nextValue())
            "secrets.get" -> JSONObject.NULL
            "cookies.list" -> JSONArray()
            "secrets.set", "log", "cookies.remove" -> null
            "net.fetch", "net.upload" -> {
                requests.incrementAndGet()
                onRequest?.invoke(method)
                if (method == "net.upload") progress(3L, 4L)
                route?.invoke(method, args) ?: JSONObject().put("status", 200).put("url", args.getJSONObject(0).getString("url"))
                    .put("headers", JSONObject().put("Content-Type", "application/json"))
                    .put("body", Base64.getEncoder().encodeToString(response.toByteArray()))
            }
            "files.read" -> "ADH/"
            "files.describe" -> requireNotNull(description)
            else -> throw PluginFailure("permission-denied", method)
        }

        fun heapBytes() = owner.submit<Long> {
            val field = CodaWorker::class.java.getDeclaredField("cx").apply { isAccessible = true }
            (field.get(worker) as com.whl.quickjs.wrapper.QuickJSContext).memoryUsedSize
        }.get()
        fun activate() = calls.activate(CodaWire.load(manifest, directory, JSONObject().put("platform", "android")
            .put("language", "zh-Hans-CN").put("appVersion", BuildConfig.VERSION_NAME).put("deviceId", deviceId)))
        fun invoke(member: String, vararg args: Any, capability: String = "search@1"): Any? =
            calls.invoke(id, capability, member, JSONArray(args.toList()))

        private fun request(name: String, sequence: Int, bytes: ByteArray) = calls.request(name, sequence, bytes)
        private fun timer(id: Int, delay: Long?) {
            timers.remove(id)?.cancel(false)
            if (delay != null) timers[id] = owner.schedule({ send("timer", CodaWire.args(id)) }, delay, TimeUnit.MILLISECONDS)
        }
        private fun send(operation: String, payload: ByteArray) {
            owner.execute {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget)
                try {
                    worker.run(operation, payload, deadline)
                } catch (error: Throwable) {
                    calls.close(if (System.nanoTime() >= deadline) "timeout" else "script")
                }
            }
        }
        override fun close() {
            calls.close()
            owner.submit {
                timers.values.forEach { it.cancel(false) }
                worker.close()
            }.get(5, TimeUnit.SECONDS)
            owner.shutdownNow()
        }
    }

    private fun script(js: String, capability: String = "search@1", run: Fixture.() -> Unit) {
        val dir = Files.createTempDirectory("coda-v1-test").toFile()
        try {
            dir.resolve("plugin.json").writeText("""{"coda":1,"id":"demo","name":"demo","main":"index.js","version":"1.0",
                "sources":[{"id":"demo","name":"Demo","requires":["$capability"]},{"id":"other","name":"Other","requires":[]}]}""")
            dir.resolve("index.js").writeText(js)
            Fixture(dir).use { it.run() }
        } finally { dir.deleteRecursively() }
    }

    @Test fun discoversActualMethodsPreservesThisAndDispatchesChanged() = script("""
        module.exports.default = {async activate(coda) {
          await Promise.resolve();
          const handle = coda.sources.register({id:'demo',getAvailability(){return this.id},capabilities:{
            'search@1': new class {
              versions(){return [coda.version,coda.device.appVersion]}
              get label(){return '测试'}
              async run(x) {
                this.state = x;
                await new Promise(r=>{const id=setInterval(()=>{clearInterval(id);r()},2)});
                handle.changed();
                return [this.label,x,typeof __coda_host__,typeof lx,typeof __coda_setup__];
              }
              fail(){throw coda.sources.error('not-found','没有',{code:2})}
            }
          }});
          coda.sources.register({id:'other',capabilities:{'x.other':{run(){return 3}}}});
        }};
    """) {
        val all = activate()
        assertEquals(2, all.length())
        assertEquals("demo", invoke("getAvailability", capability = ""))
        val versions = invoke("versions") as JSONArray
        assertEquals(2, versions.length())
        assertEquals(CODA_PLUGIN_HOST_VERSION, versions.getString(0))
        assertEquals(BuildConfig.VERSION_NAME, versions.getString(1))
        assertEquals(3, calls.invoke("other", "x.other", "run", JSONArray()))
        val result = invoke("run", "📀") as JSONArray
        assertEquals("""["测试","📀","undefined","undefined","undefined"]""", result.toString())
        assertEquals(1, changes.get())
        assertEquals("📀", calls.registration(id)!!.getJSONObject("search@1").getString("state"))
        val error = assertThrows(PluginFailure::class.java) { invoke("fail") }
        assertEquals("not-found", error.code)
        assertEquals("没有", error.message)
        assertEquals(2, (error.details as JSONObject).getInt("code"))
        assertEquals("unsupported", assertThrows(PluginFailure::class.java) { invoke("label") }.code)
    }

    @Test fun webLoginFailureKeepsOnlyEvidenceFromTheCurrentStep() = script("""
        exports.activate = coda => coda.sources.register({id:'demo',capabilities:{'auth@1':{
          async webLogin(step) {
            if (step !== 'before') await coda.ui.openWebSession({});
            if (step === 'cancel') throw coda.sources.error('cancelled','private');
            if (step !== 'callback') await coda.net.fetch('https://test.invalid/a',
              {form:{grant_type:step === 'refresh' ? 'refresh_token' : 'authorization_code',code:'private'}});
            if (step === 'profile') await coda.net.fetch('https://test.invalid/b',{json:{}});
            throw coda.sources.error('refused','private');
          }
        }}});
    """, "auth@1") {
        activate()
        fun failure(step: String) = assertThrows(PluginFailure::class.java) {
            invoke("webLogin", step, capability = "auth@1")
        }
        page = { JSONObject().put("url", "https://test.invalid/login?error=access_denied") }
        assertEquals("oauth-denied", failure("cancel").code)
        assertEquals("oauth-denied", failure("callback").code)
        page = { JSONObject().put("url", "https://test.invalid/login?code=private") }
        assertEquals("cancelled", failure("cancel").code)
        assertEquals(LoginReason.TokenExchange, loginIssue(failure("exchange")).reason)
        for (step in listOf("before", "callback", "refresh", "profile")) {
            assertEquals(step, LoginReason.Refused, loginIssue(failure(step)).reason)
        }
        onRequest = { throw java.net.SocketTimeoutException("private") }
        val timeout = loginIssue(failure("exchange"))
        assertEquals(LoginReason.TokenExchange, timeout.reason)
        assertEquals("timeout", timeout.errorCode)
        assertFalse(timeout.message.orEmpty().contains("private"))
        onRequest = { throw PluginFailure("permission-denied", "private") }
        assertEquals(LoginReason.Access, loginIssue(failure("exchange")).reason)
    }

    @Test fun codecAndCryptoVectors() = script("""
        exports.activate = coda => coda.sources.register({id:'demo',capabilities:{'search@1':{
          async run(data){
            const c=coda.codec, k=coda.crypto;
            const view=new Uint8Array([8,0,255,128,4]).subarray(1,4);
            const key=c.hex.decode('000102030405060708090a0b0c0d0e0f');
            const zero=new Uint8Array(16);
            const tag=k.aes.encrypt(zero,zero,{mode:'gcm',iv:zero.slice(0,12)});
            const back=k.aes.decrypt(tag.slice(0,16),zero,{mode:'gcm',iv:zero.slice(0,12),tag:tag.slice(16)});
            return {
              data:new TextDecoder().decode(new TextEncoder().encode(data)),
              big:2n**80n,
              md5:k.md5('abc'), hmac:k.hmac('sha256','key','The quick brown fox jumps over the lazy dog'),
              aes:k.aes.encrypt({hex:'00112233445566778899aabbccddeeff'},key,{mode:'ecb',padding:false,output:'hex'}),
              des:k.des.encrypt({hex:'0123456789abcdef'},{hex:'133457799BBCDFF1'},{mode:'ecb',padding:false,output:'hex'}),
              gcm:c.hex.encode(tag),back:c.hex.encode(back),
              view:c.hex.encode(c.concat(view,new DataView(view.buffer,2,2),{base64:'YQ=='},[65])),
              formats:['raw','gzip','zlib'].map(f=>c.hex.encode(c.zlib.inflate(c.zlib.deflate(view,f),f))),
              bytes:c.hex.encode(await coda.files.read('test')),
              timing:coda.decrypt.lrcxTiming('[kuwo:13]')(17,3),
              random:k.randomBytes(16).length,
              url:new URL('../x?a=two words','https://test.invalid/a/b').href,
              empty:c.hex.encode(c.utf8.encode('')), fallback:coda.storage.get('missing','fallback'),
              scheme:coda.decrypt.schemes().lyrics
            }
          }
        }}});
    """) {
        activate()
        val unicode = "中\u0000文🔊'\"\\"
        val result = invoke("run", unicode) as JSONObject
        assertEquals(unicode, result.getString("data"))
        assertEquals("1208925819614629174706176", result.getString("big"))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", result.getString("md5"))
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8", result.getString("hmac"))
        assertEquals("69c4e0d86a7b0430d8cdb78070b4c55a", result.getString("aes"))
        assertEquals("85e813540f0ab405", result.getString("des"))
        assertEquals("0388dace60b6a392f328c2b971b2fe78ab6e47d42cec13bdf53a67b21257bddf", result.getString("gcm"))
        assertEquals("00".repeat(16), result.getString("back"))
        assertEquals("00ff80ff806141", result.getString("view"))
        assertEquals("""["00ff80","00ff80","00ff80"]""", result.getJSONArray("formats").toString())
        assertEquals("0031ff", result.getString("bytes"))
        assertEquals(10, result.getJSONObject("timing").getInt("start"))
        assertEquals(7, result.getJSONObject("timing").getInt("duration"))
        assertEquals(16, result.getInt("random"))
        assertEquals("https://test.invalid/x?a=two%20words", result.getString("url"))
        assertEquals("", result.getString("empty"))
        assertEquals("fallback", result.getString("fallback"))
    }

    @Test fun cpuDeadlineAndAsyncWaitAreIndependent() = script("""
        module.exports.activate = coda => coda.sources.register({id:'demo',capabilities:{'search@1':{
          async wait(){await new Promise(r=>setTimeout(r,200));return 42},
          spin(){while(true){}}
        }}});
    """) {
        activate()
        budget = 100
        assertEquals(42, invoke("wait"))
        assertEquals("timeout", assertThrows(PluginFailure::class.java) { invoke("spin") }.code)
    }

    @Test fun interruptionTargetsOneHostJobAndRetainsOtherState() = script("""
        function activate(coda) {
          const cache = new Map();
          coda.sources.register({id:'demo',capabilities:{'search@1':{
            async blocked(){await coda.net.fetch('https://test.invalid');cache.set('stale',true)},
            async upload(){
              let sent=0;
              await coda.net.upload('https://test.invalid',{file:'handle',onProgress(n){sent=n}});
              return [sent, cache.has('stale'),cache.get('key')];
            },
            set(){cache.set('key','QR')}
          }}});
        }
    """) {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val uploading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        onRequest = { method ->
            if (method == "net.fetch") {
                CodaHostJob.attach { cancelled.countDown() }.use {
                    started.countDown()
                    resume.await(5, TimeUnit.SECONDS)
                }
            } else {
                uploading.countDown()
                resume.await(5, TimeUnit.SECONDS)
            }
        }
        activate()
        invoke("set")
        val search = FutureTask { invoke("blocked") }
        val upload = FutureTask { invoke("upload") }
        Thread(search).start()
        Thread(upload).start()
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertTrue(uploading.await(3, TimeUnit.SECONDS))
            search.cancel(true)
            assertTrue(cancelled.await(3, TimeUnit.SECONDS))
        } finally { resume.countDown() }
        assertEquals("""[3,false,"QR"]""", upload.get(3, TimeUnit.SECONDS).toString())
        assertTrue(calls.active)
    }

    @Test fun asyncOriginFollowsRepliesAndTimersOnlyUntilSettlement() = script("""
        exports.activate = async coda => {
          const fetch = () => coda.net.fetch('https://test.invalid');
          await fetch();
          coda.sources.register({id:'demo',capabilities:{'search@1':{
            async run(){
              await fetch();
              await new Promise(resolve=>setTimeout(resolve,1));
              await fetch();
              setTimeout(fetch,1);
            }
          }}});
        };
    """) {
        val origins = LinkedBlockingQueue<Pair<String?, String?>>()
        onAsync = { capability, member -> origins.add(capability to member) }
        activate()
        invoke("run")
        assertEquals(null to null, origins.poll())
        assertEquals("search@1" to "run", origins.poll())
        assertEquals("search@1" to "run", origins.poll())
        assertEquals(null to null, origins.poll(3, TimeUnit.SECONDS))
    }

    @Test fun hostRejectionsPreserveCodesAndDoNotStopTheWorker() = script("""
        exports.activate = coda => coda.sources.register({id:'demo',capabilities:{'search@1':{
          async run(){return (await coda.net.fetch('https://test.invalid')).status}
        }}});
    """) {
        activate()
        for ((error, expected) in listOf(
            InterruptedException() to "cancelled", CancellationException() to "cancelled",
            java.util.concurrent.TimeoutException() to "timeout",
            java.net.SocketTimeoutException() to "timeout",
            IllegalStateException("private") to "script",
            PluginFailure("permission-denied", "blocked") to "permission-denied",
            java.io.IOException("private") to "network",
        )) {
            onRequest = { throw error }
            val failure = assertThrows(PluginFailure::class.java) { invoke("run") }
            assertEquals(expected, failure.code)
            assertFalse(failure.message.orEmpty().contains("private"))
        }
        onRequest = null
        assertEquals(200, invoke("run"))
    }

    @Test fun invalidReplyEncodingIsNotANetworkFailure() {
        val bytes = CodaWire.asyncReply(23, "net.fetch") { Double.NaN }
        val frame = CodaWire.array(bytes.toString(Charsets.UTF_8))
        assertEquals(23, frame.getInt(0))
        assertFalse(frame.getBoolean(1))
        assertEquals("invalid-response", frame.getJSONObject(2).getString("code"))
    }

    @Test fun unexpectedRegistrationFailsWithSourceError() = script("""
        module.exports.activate = coda => coda.sources.register({id:'undeclared',capabilities:{'search@1':{}}});
    """) {
        assertEquals("invalid-source", assertThrows(PluginFailure::class.java) { activate() }.code)
    }

    @Test fun serializationAndLargeBinaryFrames() = script("""
        exports.activate = coda => coda.sources.register({id:'demo',capabilities:{'search@1':{
          run(){
            const c=coda.codec;
            const large=new Uint8Array(3*1024*1024+17);
            large[large.length-1]=241;
            const copy=c.base64.decode(c.base64.encode(large));
            coda.storage.set('v',null);
            return [copy.length,copy[copy.length-1],coda.storage.get('v',42),coda.storage.get('missing',42),
              c.hex.encode(c.latin1.encode(atob(btoa('a\0ÿ'))))];
          }
        }}});
    """) {
        activate()
        assertEquals("""[3145745,241,null,42,"6100ff"]""", invoke("run").toString())
    }

    @Test fun cryptoDiagnosticsAreRedactedAndBoundToOneInvocationEvenOnFallback() = script("""
        exports.activate = coda => coda.sources.register({id:'demo',capabilities:{'search@1':{
          async searchSongs(mode) {
            if (mode === 'cipher') return coda.crypto.aes.encrypt('sensitive','short');
            if (mode !== 'direct') {
              try { return coda.crypto.rsa.encrypt('sensitive', 'invalid-key'); }
              catch (e) { if (mode === 'fail') throw e; }
            }
            if (mode === 'recovered') return [];
            await coda.net.fetch('https://test.invalid/fallback');
            throw coda.sources.error('network', 'sensitive');
          }
        }}});
    """) {
        activate()
        route = { _, _ -> JSONObject().put("status", 500).put("body", "").put("headers", JSONObject()) }
        fun failure(mode: String) = assertThrows(PluginFailure::class.java) { invoke("searchSongs", mode) }
        val invalid = failure("fail")
        assertEquals("crypto", invalid.code)
        assertEquals(PluginCryptoStep.RsaImport, invalid.cryptoStep)
        assertEquals(PluginCryptoStep.Cipher, failure("cipher").cryptoStep)
        val fallback = failure("fallback")
        assertEquals("network", fallback.code)
        assertEquals(500, fallback.responseStatus)
        assertTrue("HTTP 500" in pluginProblem(fallback))
        val fields = PluginLogFields.create(manifest, PluginStage.Call, PluginOutcome.Failed, "search@1.searchSongs", fallback)
        assertEquals(PluginCryptoStep.RsaImport.label, PluginLogFields.read(fields.json()).phase)
        assertFalse(fields.json().toString().contains("sensitive"))
        assertFalse(fields.json().toString().contains("invalid-key"))
        assertEquals(0, (invoke("searchSongs", "recovered") as JSONArray).length())
        assertNull(failure("direct").cryptoStep)
    }

    @Test fun rsaRawModulusAndOaepRoundTrip() = script("""
        module.exports.activate = coda => coda.sources.register({id:'demo',capabilities:{'search@1':{
          encrypt(key,padding){return coda.crypto.rsa.encrypt('abc',key,{padding,output:'base64'})}
        }}});
    """) {
        activate()
        val pair = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val public = pair.public as java.security.interfaces.RSAPublicKey
        val raw = Base64.getDecoder().decode(invoke("encrypt", public.modulus.toString(16), "none") as String)
        assertEquals(java.math.BigInteger("616263", 16).modPow(public.publicExponent, public.modulus), java.math.BigInteger(1, raw))
        val pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(public.encoded) + "\n-----END PUBLIC KEY-----"
        val bytes = Base64.getDecoder().decode(invoke("encrypt", pem, "oaep-sha256") as String)
        val decrypt = javax.crypto.Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        decrypt.init(javax.crypto.Cipher.DECRYPT_MODE, pair.private, javax.crypto.spec.OAEPParameterSpec("SHA-256", "MGF1",
            java.security.spec.MGF1ParameterSpec.SHA256, javax.crypto.spec.PSource.PSpecified.DEFAULT))
        assertArrayEquals("abc".toByteArray(), decrypt.doFinal(bytes))

        // A 2048-bit key has a sign octet and a two-byte DER length. Exercise both
        // raw Base64 and PEM without depending on a separately distributed archive.
        val modulus = public.modulus.toByteArray()
        assertEquals(257, modulus.size)
        val der = CodaCodec.hex("3082010a02820101") + modulus + CodaCodec.hex("0203010001")
        val key = Base64.getEncoder().encodeToString(der)
        val pkcs = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding")
        pkcs.init(javax.crypto.Cipher.DECRYPT_MODE, pair.private)
        for (input in listOf(key, "-----BEGIN RSA PUBLIC KEY-----\n$key\n-----END RSA PUBLIC KEY-----")) {
            val encrypted = Base64.getDecoder().decode(invoke("encrypt", input, "pkcs1") as String)
            assertArrayEquals("abc".toByteArray(), pkcs.doFinal(encrypted))
        }
        for (invalid in listOf(der + 0, der.dropLast(1).toByteArray(), der.clone().apply { this[8] = -1 })) {
            val failure = assertThrows(PluginFailure::class.java) {
                invoke("encrypt", Base64.getEncoder().encodeToString(invalid), "pkcs1")
            }
            assertEquals(PluginCryptoStep.RsaImport, failure.cryptoStep)
        }
    }

    @Test fun unmodifiedSdkSample() {
        val sample = System.getenv("CODA_PLUGIN_SAMPLE")
        assumeTrue(sample != null)
        Fixture(File(sample!!)).use {
            it.activate()
            it.response = """{"results":[{"trackId":43,"trackName":"曲","previewUrl":"https://example.invalid/a"}],"resultCount":1}"""
            val page = it.invoke("searchSongs", "曲", 3, 0) as JSONObject
            val song = page.getJSONArray("items").getJSONObject(0)
            assertEquals("43", song.getString("id"))
            val stream = it.invoke("getAudioSource", song, capability = "playback.audio@1") as JSONObject
            assertEquals("https://example.invalid/a", stream.getString("url"))
            assertEquals(1, it.requests.get())
        }
    }

    @Test fun qrUsesOneIsolatedPageUntilCancelled() {
        val root = System.getenv("CODA_PLUGINS_DIR")
        assumeTrue(root != null)
        val directory = File(root!!, "qishui")
        assumeTrue("coda.ui.openPage" in directory.resolve("index.js").readText())
        val done = CountDownLatch(1)
        val opened = AtomicInteger()
        Fixture(directory).use { script ->
            script.page = { args ->
                val action = args.getString(0)
                if (action != "open") check(args.getString(1) == "pageA")
                when (action) {
                    "open" -> {
                        val policy = PluginPagePolicy(script.manifest.hosts, emptyList(), args.getJSONObject(2))
                        check(policy.allowed.size == 3)
                        opened.incrementAndGet()
                        "pageA"
                    }
                    "cookies" -> JSONArray()
                    "evaluate" -> {
                        val values = args.getJSONObject(3)
                        if (values.has("securitySeed")) true else {
                            check(values.getString("address").contains("/get_qrcode/"))
                            val data = JSONObject().put("token", "fixture")
                                .put("qrcode_index_url", "https://bff-pc.qishui.com/?token=fixture")
                            JSONObject().put("signatureLength", 1).put("sessionTokenMatches", true)
                                .put("status", 200).put("text", JSONObject().put("data", data).toString())
                        }
                    }
                    "close" -> { done.countDown(); null }
                    else -> error("Unexpected page operation")
                }
            }
            script.activate()
            val qr = script.invoke("createQr", capability = "auth@1") as JSONObject
            assertEquals("fixture", qr.getString("key"))
            assertEquals(1, opened.get())
            script.invoke("cancelQr", "fixture", capability = "auth@1")
            assertTrue(done.await(2, TimeUnit.SECONDS))
        }
    }

    @Test fun fiveUnmodifiedPluginsInResidentContexts() {
        val root = System.getenv("CODA_PLUGINS_DIR")
        assumeTrue(root != null)
        val contexts = mutableListOf<Fixture>()
        try {
            for (name in listOf("bodian", "netease", "kugou", "qq", "qishui")) {
                val plugin = Fixture(File(root!!, name))
                contexts.add(plugin)
                val registration = plugin.activate().getJSONObject(name)
                assertTrue(registration.getJSONObject("playback.audio@1").getBoolean("getAudioSource"))
                assertTrue(registration.getJSONObject("search@1").getBoolean("searchSongs"))
                val test = JSONObject().put("userid", "42").put("token", "test").put("sessionid", "test").put("MUSIC_U", "test")
                plugin.invoke("restoreSession", test, capability = "auth@1")
            }
            for (plugin in contexts) {
                plugin.invoke("logout", capability = "auth@1")
                plugin.response = searchResponse(plugin.id)
                val previous = plugin.requests.get()
                val result = plugin.invoke("searchSongs", "音乐", 5, 0) as JSONObject
                assertEquals(0, result.getJSONArray("items").length())
                assertTrue(plugin.id, plugin.requests.get() > previous)
            }
        } finally { contexts.forEach { it.close() } }
    }

    @Test fun neteaseOriginalRestoresAccountAndCanRetryPlaylistsAfterFailedRenewal() {
        val root = System.getenv("CODA_PLUGINS_DIR")
        assumeTrue(root != null)
        Fixture(File(root!!, "netease")).use { fixture ->
            val id = fixture.id
            val credentials = CookieSession.restore(mapOf("MUSIC_U" to "fixture-login", "__csrf" to "fixture-csrf"), "42")
            val record = PluginRecord(fixture.manifest, "fixture", null, "local", null, true, true,
                mapOf(id to SourceMode.Enabled), PluginHub.defaults(fixture.manifest),
                logins = listOf(PluginLogin(id, "42", "example", null, PluginSecret(JSONObject(credentials).toString()))),
                selected = mapOf(id to "42"))
            val access = PluginAccess(record, id, "42", credentials, PluginData(JSONObject()) {}) { true }
            fixture.production = PluginNetwork(access)
            val requests = AtomicInteger()
            val renewal = CountDownLatch(1)
            val eligible = AtomicInteger()
            // Local capture only. Never send synthetic credentials over the network.
            fixture.route = { _, args ->
                val options = args.getJSONObject(0)
                val url = options.getString("url")
                if (url.endsWith("/login/token/refresh")) {
                    renewal.countDown()
                    throw PluginFailure("network", "fixture")
                }
                val header = options.getJSONObject("headers").optString("Cookie")
                if (url == "https://interface.music.163.com/eapi/user/playlist" &&
                    header.contains("MUSIC_U=fixture-login") && header.contains("__csrf=fixture-csrf") &&
                    !options.getBoolean("cookies")) eligible.incrementAndGet()
                if (requests.incrementAndGet() == 1) throw PluginFailure("network", "fixture")
                val response = """{"code":200,"playlist":[{"id":58,"name":"列表","creator":{"userId":42}}]}"""
                JSONObject().put("status", 200).put("url", url).put("headers", JSONObject())
                    .put("body", Base64.getEncoder().encodeToString(response.toByteArray()))
            }
            fixture.activate()
            fixture.invoke("restoreSession", JSONObject(credentials), capability = "auth@1")
            assertTrue(renewal.await(3, TimeUnit.SECONDS))
            assertEquals("network", assertThrows(PluginFailure::class.java) {
                fixture.invoke("getUserPlaylists", capability = "library@1")
            }.code)
            val rows = fixture.invoke("getUserPlaylists", capability = "library@1")
                .checkedScriptRows().scriptEntries(MusicProvider.Netease)
            assertEquals("58", rows.single().remoteKey)
            assertTrue(rows.single().owned)
            assertEquals(2, requests.get())
            assertEquals(2, eligible.get())
            access.close()
        }
    }

    private fun searchResponse(id: String) = when (id) {
        "netease" -> """{"code":200,"result":{"songs":[],"songCount":0}}"""
        "qq" -> """{"code":0,"req_0":{"code":0,"data":{"body":{"item_song":[]},"meta":{"sum":0}}}}"""
        "bodian" -> """{"code":200,"data":{"resultList":[],"total":0}}"""
        "kugou" -> """{"status":1,"data":{"info":[],"lists":[]}}"""
        "qishui" -> """{"ok":true,"x-helios":"fixture","x-medusa":"fixture","result_groups":[],"has_more":false}"""
        else -> error("Unknown fixture")
    }

    /** Optional host diagnostic. Reports observations, never machine-dependent pass thresholds. */
    @Test fun residentContextsBenchmark() {
        assumeTrue(System.getenv("CODA_RUNTIME_BENCH") == "1")
        val root = requireNotNull(System.getenv("CODA_PLUGINS_DIR"))
        val contexts = mutableListOf<Fixture>()
        val script = """
            lx.on(lx.EVENT_NAMES.request, ({info}) => Promise.resolve('https://cdn.example/' + info.musicInfo.id))
            lx.send(lx.EVENT_NAMES.inited, {sources: {wy: {type:'music', actions:['musicUrl'], qualitys:['128k']}}})
        """.trimIndent()
        val call = """{"id":1,"source":"wy","action":"musicUrl","info":{"musicInfo":{"id":"123"}}}""".toByteArray()
        val lx = LxWorker(File("src/main/assets/lx-host.js").readBytes())
        fun deadline() = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        fun lxCall() {
            var ok = false
            LxEvents.read(lx.execute("call", "", call, deadline())) { action, json ->
                if (action == "reply") ok = JSONObject(json).getString("url") == "https://cdn.example/123"
            }
            check(ok)
        }
        fun stats(name: String, heap: () -> Long, action: () -> Unit) {
            val os = Class.forName("java.lang.management.ManagementFactory").getMethod("getOperatingSystemMXBean").invoke(null)
            val cpu = Class.forName("com.sun.management.OperatingSystemMXBean").getMethod("getProcessCpuTime")
            val start = cpu.invoke(os) as Long
            val times = List(100) { kotlin.system.measureNanoTime(action) / 1000 }.sorted()
            val used = (cpu.invoke(os) as Long) - start
            println("$name n=100 medianUs=${times[49]} p95Us=${times[94]} heapBytes=${heap()} cpuMs=${used / 1_000_000}")
        }
        fun Fixture.search() {
            check((invoke("searchSongs", "音乐", 5, 0) as JSONObject).getJSONArray("items").length() == 0)
        }
        try {
            lx.execute("load", "{}", script.toByteArray(), deadline())
            for (name in listOf("bodian", "netease", "kugou", "qq", "qishui")) {
                val elapsed = kotlin.system.measureNanoTime {
                    val plugin = Fixture(File(root, name))
                    contexts.add(plugin)
                    plugin.response = searchResponse(name)
                    plugin.activate()
                }
                println("$name startupUs=${elapsed / 1000}")
            }
            repeat(20) {
                lxCall()
                contexts.forEach { it.search() }
            }
            for (plugin in contexts) stats(plugin.id, plugin::heapBytes) { plugin.search() }
            stats("LX", {
                val field = LxWorker::class.java.getDeclaredField("context").apply { isAccessible = true }
                (field.get(lx) as com.whl.quickjs.wrapper.QuickJSContext).memoryUsedSize
            }, ::lxCall)
        } finally {
            contexts.forEach { it.close() }
            lx.close()
        }
    }
}
