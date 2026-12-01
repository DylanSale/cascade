/*
 * Copyright 2026 Dylan Sale
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.mindphunk.cascade.compiler

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.system.measureTimeMillis
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Red/Green TDD test suite covering all 12 findings from the pure-DAG refactor code review.
 */
class CascadePureDagReviewFixesTest {

    private suspend fun invokeSuspendMethod(
        instance: Any,
        methodName: String,
        vararg args: Pair<Class<*>, Any?>,
    ): Any? {
        val paramTypes = args.map { it.first }.toTypedArray() + Continuation::class.java
        val method = instance.javaClass.getMethod(methodName, *paramTypes)
        return suspendCoroutine { cont ->
            val rawCont = object : Continuation<Any?> {
                override val context: CoroutineContext = cont.context
                override fun resumeWith(result: Result<Any?>) {
                    result.fold(
                        onSuccess = { cont.resume(it) },
                        onFailure = { cont.resumeWithException(it) },
                    )
                }
            }
            val invokeArgs = args.map { it.second }.toTypedArray() + rawCont
            val res = method.invoke(instance, *invokeArgs)
            if (res !== COROUTINE_SUSPENDED) {
                cont.resume(res)
            }
        }
    }

    @Test
    fun `1 - FIR rejects calling pure @Cascade function inside cascadeWithContext`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext

            class BadWithContext {
                @Cascade
                fun pureNode(x: Int): Int = x + 1

                suspend fun run(): Int = cascadeWithContext {
                    pureNode(5)
                }
            }
            """.trimIndent(),
            fileName = "BadWithContext.kt",
        )
        assertFalse(result.isSuccess, "Calling pure @Cascade inside cascadeWithContext must be rejected in FIR")
        assertTrue(
            result.errors.any { it.message.contains("can only be invoked from another @Cascade") },
            "Expected CASCADE_CALL_OUTSIDE_CONTEXT, got: ${result.errors}",
        )
    }

    @Test
    fun `2 - default parameters on @Cascade functions compile and run cleanly`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf

            class DefaultParamService {
                private fun loadBase(): Int = cascadeLeaf { 30 }

                @Cascade
                fun addWithDefault(a: Int, b: Int = 12): Int = a + b

                suspend fun runDefault(): Int = cascade {
                    addWithDefault(loadBase())
                }

                suspend fun runExplicit(): Int = cascade {
                    addWithDefault(loadBase(), 5)
                }
            }
            """.trimIndent(),
            fileName = "DefaultParamService.kt",
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.review.DefaultParamService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals(42, invokeSuspendMethod(instance, "runDefault"))
        assertEquals(35, invokeSuspendMethod(instance, "runExplicit"))
    }

    @Test
    fun `3 - generic @Cascade functions preserve call-site type substitution`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf

            class GenericService {
                private fun loadName(): String = cascadeLeaf { "cascade" }

                @Cascade
                fun <T> wrapInPair(value: T, tag: Int): Pair<T, Int> = value to tag

                suspend fun run(): String = cascade {
                    val p = wrapInPair(loadName(), 7)
                    "${'$'}{p.first}:${'$'}{p.second}"
                }
            }
            """.trimIndent(),
            fileName = "GenericService.kt",
        )
        assertTrue(result.isSuccess, "Expected generic @Cascade to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.review.GenericService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("cascade:7", invokeSuspendMethod(instance, "run"))
    }

    @Test
    fun `4a - FIR rejects mutable var reassignment inside pure @Cascade functions`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade

            class MutableVarService {
                @Cascade
                fun badMut(a: Int): Int {
                    var x = a
                    x = x + 1
                    return x
                }
            }
            """.trimIndent(),
            fileName = "MutableVarService.kt",
        )
        assertFalse(result.isSuccess, "Mutable var inside @Cascade must be rejected in FIR")
        assertTrue(
            result.errors.any { it.message.contains("Mutable") || it.message.contains("var") },
            "Expected mutable var diagnostic, got: ${result.errors}",
        )
    }

    @Test
    fun `4b - statement-level early return inside @Cascade is lowered cleanly`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf

            class EarlyReturnService {
                private fun loadFlag(v: Boolean): Boolean = cascadeLeaf { v }
                private fun loadExpensive(): String = cascadeLeaf { "expensive" }

                @Cascade
                fun pick(fast: Boolean): String {
                    if (loadFlag(fast)) {
                        return "fast-path"
                    }
                    return loadExpensive()
                }

                suspend fun run(fast: Boolean): String = cascade { pick(fast) }
            }
            """.trimIndent(),
            fileName = "EarlyReturnService.kt",
        )
        assertTrue(result.isSuccess, "Expected early return @Cascade to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.review.EarlyReturnService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("fast-path", invokeSuspendMethod(instance, "run", Boolean::class.java to true))
        assertEquals("expensive", invokeSuspendMethod(instance, "run", Boolean::class.java to false))
    }

    @Test
    fun `5 - cascadeMap and tapWithLazy work inside multi-statement if branches`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.WarmStream
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf
            import com.mindphunk.cascade.runtime.cascadeMap
            import com.mindphunk.cascade.runtime.tapWithLazy
            import com.mindphunk.cascade.runtime.collectToList
            import com.mindphunk.cascade.runtime.warmStream

            class BranchIntrinsicsService {
                private fun doubleLeaf(n: Int): Int = cascadeLeaf { n * 2 }
                private fun loadStream(): WarmStream<Int> = warmStream { emit ->
                    emit(1)
                    emit(2)
                }
                private fun collectAll(s: WarmStream<Int>): List<Int> = cascadeLeaf { s.collectToList() }
                private fun loadTag(): String = cascadeLeaf { "tag" }

                @Cascade
                fun runInBranch(useMap: Boolean): List<Int> {
                    val out = if (useMap) {
                        val nums = listOf(3, 4)
                        nums.cascadeMap { n -> doubleLeaf(n) }
                    } else {
                        val s = loadStream()
                        val (res, _) = s.tapWithLazy(loadTag()) { item, _, _, t -> "${'$'}t:${'$'}item" }
                        collectAll(res)
                    }
                    return out
                }

                suspend fun execute(useMap: Boolean): List<Int> = cascade { runInBranch(useMap) }
            }
            """.trimIndent(),
            fileName = "BranchIntrinsicsService.kt",
        )
        assertTrue(result.isSuccess, "Expected cascadeMap/tapWithLazy in branch to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.review.BranchIntrinsicsService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals(listOf(6, 8), invokeSuspendMethod(instance, "execute", Boolean::class.java to true))
        assertEquals(listOf(1, 2), invokeSuspendMethod(instance, "execute", Boolean::class.java to false))
    }

    @Test
    fun `6 - @Memoize distinguishes different receiver instances in the same cascade block`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.Memoize
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf

            class TenantRepo(private val prefix: String) {
                @Cascade
                @Memoize
                fun load(id: Int): String = cascadeLeaf { "${'$'}prefix-${'$'}id" }
            }

            class MultiReceiverRunner {
                suspend fun run(): String {
                    val repoA = TenantRepo("A")
                    val repoB = TenantRepo("B")
                    return cascade {
                        val a = repoA.load(1)
                        val b = repoB.load(1)
                        "${'$'}a|${'$'}b"
                    }
                }
            }
            """.trimIndent(),
            fileName = "MultiReceiverRunner.kt",
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.review.MultiReceiverRunner")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("A-1|B-1", invokeSuspendMethod(instance, "run"))
    }

    @Test
    fun `7a - data class with defaulted constructor args preserves per-field LazyProduct pruning`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf
            import java.util.concurrent.atomic.AtomicInteger

            data class DefaultedBox(val a: Int, val b: Int = 99)

            class DefaultedStructService(
                val aCalls: AtomicInteger = AtomicInteger(0),
            ) {
                private fun loadA(): Int = cascadeLeaf {
                    aCalls.incrementAndGet()
                    10
                }

                @Cascade
                fun buildBox(): DefaultedBox = DefaultedBox(a = loadA())

                suspend fun readOnlyDefaultedB(): Int = cascade {
                    buildBox().b
                }
            }
            """.trimIndent(),
            fileName = "DefaultedStructService.kt",
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.review.DefaultedStructService")
        val instance = cls.getDeclaredConstructor().newInstance()
        val bVal = invokeSuspendMethod(instance, "readOnlyDefaultedB")
        val aCalls = (cls.getMethod("getACalls").invoke(instance) as AtomicInteger).get()
        assertEquals(99, bVal)
        assertEquals(0, aCalls, "Reading defaulted field .b must not evaluate unread lazy field .a")
    }

    @Test
    fun `7b - reading one field of a Pair inside an if branch does not evaluate sibling field`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf
            import java.util.concurrent.atomic.AtomicInteger

            class BranchProjectionService(
                val firstCalls: AtomicInteger = AtomicInteger(0),
            ) {
                private fun loadFirst(): String = cascadeLeaf {
                    firstCalls.incrementAndGet()
                    "unused-first"
                }

                private fun loadSecond(): String = cascadeLeaf { "used-second" }

                @Cascade
                fun buildPair(): Pair<String, String> = loadFirst() to loadSecond()

                @Cascade
                fun pickInBranch(flag: Boolean): String {
                    val p = buildPair()
                    return if (flag) "got:${'$'}{p.second}" else "none"
                }

                suspend fun run(): String = cascade { pickInBranch(true) }
            }
            """.trimIndent(),
            fileName = "BranchProjectionService.kt",
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.review.BranchProjectionService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("got:used-second", invokeSuspendMethod(instance, "run"))
        val firstCalls = (cls.getMethod("getFirstCalls").invoke(instance) as AtomicInteger).get()
        assertEquals(0, firstCalls, "Projecting p.second inside an if-branch must not evaluate sibling p.first")
    }

    @Test
    fun `7d - multi-statement if branch projecting Pair field does not evaluate sibling`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf
            import java.util.concurrent.atomic.AtomicInteger

            class MultiStmtBranchProjectionService(
                val firstCalls: AtomicInteger = AtomicInteger(0),
            ) {
                private fun loadFirst(): String = cascadeLeaf {
                    firstCalls.incrementAndGet()
                    "unused-first"
                }

                private fun loadSecond(): String = cascadeLeaf { "used-second" }

                @Cascade
                fun buildPair(): Pair<String, String> = loadFirst() to loadSecond()

                @Cascade
                fun pickInMultiStmtBranch(flag: Boolean): String {
                    val p = buildPair()
                    return if (flag) {
                        val prefix = "multi:"
                        "${'$'}prefix${'$'}{p.second}"
                    } else {
                        "none"
                    }
                }

                suspend fun run(): String = cascade { pickInMultiStmtBranch(true) }
            }
            """.trimIndent(),
            fileName = "MultiStmtBranchProjectionService.kt",
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.review.MultiStmtBranchProjectionService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("multi:used-second", invokeSuspendMethod(instance, "run"))
        val firstCalls = (cls.getMethod("getFirstCalls").invoke(instance) as AtomicInteger).get()
        assertEquals(0, firstCalls, "Multi-statement branch projecting p.second must not evaluate sibling p.first")
    }

    @Test
    fun `7c - multi-statement if branch prefetches independent @Cascade calls in parallel`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf
            import kotlinx.coroutines.delay

            class ParallelBranchService {
                private fun slowA(): Int = cascadeLeaf {
                    delay(80)
                    10
                }

                private fun slowB(): Int = cascadeLeaf {
                    delay(80)
                    32
                }

                @Cascade
                fun compute(flag: Boolean): Int = if (flag) {
                    val a = slowA()
                    val b = slowB()
                    a + b
                } else {
                    0
                }

                suspend fun run(): Int = cascade { compute(true) }
            }
            """.trimIndent(),
            fileName = "ParallelBranchService.kt",
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.review.ParallelBranchService")
        val instance = cls.getDeclaredConstructor().newInstance()
        var value: Any? = null
        val elapsedMs = measureTimeMillis {
            value = invokeSuspendMethod(instance, "run")
        }
        assertEquals(42, value)
        assertTrue(elapsedMs < 140, "Two 80ms leaves inside an if-branch should prefetch in parallel, took ${elapsedMs}ms")
    }

    @Test
    fun `8 - FIR requires @Cascade on internal cascadeLeaf functions for friend-module safety`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.cascadeLeaf

            class InternalLeafService {
                internal fun missingAnnotation(): String = cascadeLeaf { "oops" }
            }
            """.trimIndent(),
            fileName = "InternalLeafService.kt",
        )
        assertFalse(result.isSuccess, "Unannotated internal cascadeLeaf must be rejected by FIR")
        assertTrue(
            result.errors.any { it.message.contains("must be explicitly annotated with @Cascade") },
            "Expected PUBLIC_CASCADE_LEAF_REQUIRES_ANNOTATION, got: ${result.errors}",
        )
    }

    @Test
    fun `10 - FIR rejects override suspend fun implementing a @Cascade interface method`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade

            interface Api {
                @Cascade
                fun load(): Int
            }

            class BadImpl : Api {
                override suspend fun load(): Int = 1
            }
            """.trimIndent(),
            fileName = "BadOverrideSuspend.kt",
        )
        assertFalse(result.isSuccess)
        assertTrue(
            result.errors.any { it.message.contains("cannot be 'suspend'") },
            "Expected CASCADE_CANNOT_BE_SUSPEND on override suspend fun, got: ${result.errors}",
        )
    }

    @Test
    fun `11 - FIR rejects non-literal lambda passed to cascade or cascadeMap`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade

            class BadNonLiteral {
                suspend fun run(fn: @Cascade () -> Int): Int = cascade(block = fn)
            }
            """.trimIndent(),
            fileName = "BadNonLiteral.kt",
        )
        assertFalse(result.isSuccess, "Non-literal lambda passed to cascade() must be rejected in FIR")
        assertTrue(
            result.errors.any { it.message.contains("lambda literal") },
            "Expected CASCADE_LAMBDA_LITERAL_REQUIRED, got: ${result.errors}",
        )
    }

    @Test
    fun `12 - CascadeDagExporter excludes cascade-runtime intrinsics like cascadeMap and tapWithLazy`() {
        val dagDir = Files.createTempDirectory("cascade-dag-filter-test").toFile()
        val result = CascadeCompilerTestHarness.compile(
            fileName = "FilterTest.kt",
            dagOutputDir = dagDir.absolutePath,
            sourceCode = """
                package test.review

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import com.mindphunk.cascade.runtime.cascadeMap

                class FilterService {
                    private fun leaf(n: Int): Int = cascadeLeaf { n * 2 }

                    @Cascade
                    fun mapAll(xs: List<Int>): List<Int> = xs.cascadeMap { leaf(it) }

                    suspend fun run(): List<Int> = cascade { mapAll(listOf(1, 2)) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val json = dagDir.listFiles { f -> f.name.endsWith(".cascade-dag.json") }!!.first().readText()
        assertFalse(json.contains("com.mindphunk.cascade.runtime.cascadeMap"), "Runtime intrinsic cascadeMap should not appear as a DAG node: $json")
        assertTrue(json.contains("\"name\": \"FilterService.mapAll\""), json)
        assertTrue(json.contains("\"name\": \"FilterService.leaf\""), json)
    }

    @Test
    fun `13 - multi-argument cascadeLeaf prefetches captured lazy arguments in parallel`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.review

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf
            import kotlinx.coroutines.delay

            class ParallelLeafArgsService {
                private fun slowA(): Int = cascadeLeaf {
                    delay(80)
                    10
                }

                private fun slowB(): Int = cascadeLeaf {
                    delay(80)
                    32
                }

                private fun combineLeaf(a: Int, b: Int): Int = cascadeLeaf {
                    a + b
                }

                @Cascade
                fun total(): Int = combineLeaf(slowA(), slowB())

                suspend fun run(): Int = cascade { total() }
            }
            """.trimIndent(),
            fileName = "ParallelLeafArgsService.kt",
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.review.ParallelLeafArgsService")
        val instance = cls.getDeclaredConstructor().newInstance()
        var value: Any? = null
        val elapsedMs = measureTimeMillis {
            value = invokeSuspendMethod(instance, "run")
        }
        assertEquals(42, value)
        assertTrue(elapsedMs < 140, "Two 80ms args passed to cascadeLeaf must prefetch in parallel, took ${elapsedMs}ms")
    }

    @Test
    fun `14 - IR detects cross-file mutual recursion between @Cascade functions`() {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "FileA.kt",
            sourceCode = """
                package test.review.cross

                import com.mindphunk.cascade.runtime.Cascade

                @Cascade
                fun ping(n: Int): Int = if (n <= 0) 0 else pong(n - 1)
            """.trimIndent(),
            extraSources = mapOf(
                "FileB.kt" to """
                    package test.review.cross

                    import com.mindphunk.cascade.runtime.Cascade

                    @Cascade
                    fun pong(n: Int): Int = ping(n - 1)
                """.trimIndent(),
            ),
        )
        assertFalse(result.isSuccess, "Cross-file mutual recursion must be rejected by IR cycle checker")
        assertTrue(
            result.errors.any { it.message.contains("Recursive or mutually recursive @Cascade calls") },
            "Expected IR cycle detection error, got: ${result.errors}",
        )
    }

    @Test
    fun `15 - pure @Cascade DAG with randomAccessStream skip-take coalesces catalog entries into 1 batch`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "BatchedCatalogStreamService.kt",
            sourceCode = """
                package test.review

                import com.mindphunk.cascade.runtime.BatchLoader
                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.WarmStream
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import com.mindphunk.cascade.runtime.collectToList
                import com.mindphunk.cascade.runtime.randomAccessStream
                import java.util.concurrent.atomic.AtomicInteger

                class BatchedCatalogStreamService(
                    val batchCalls: AtomicInteger = AtomicInteger(0),
                ) {
                    private val loader = BatchLoader<Int, String>(groupName = "compilerCatalog", windowMs = 60_000L) { ids ->
                        batchCalls.incrementAndGet()
                        ids.associateWith { "entry-${'$'}it" }
                    }

                    private fun openPage(offset: Int, limit: Int): WarmStream<String> =
                        randomAccessStream(size = 500) { idx ->
                            loader.load(idx)
                        }.skip(offset).take(limit)

                    private fun drain(s: WarmStream<String>): List<String> = cascadeLeaf {
                        s.collectToList()
                    }

                    @Cascade
                    fun fetchPage(offset: Int, limit: Int): List<String> = drain(openPage(offset, limit))

                    suspend fun run(): List<String> = cascade { fetchPage(490, 4) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.review.BatchedCatalogStreamService")
        val instance = cls.getDeclaredConstructor().newInstance()
        val page = invokeSuspendMethod(instance, "run")
        val batches = (cls.getMethod("getBatchCalls").invoke(instance) as AtomicInteger).get()
        assertEquals(listOf("entry-490", "entry-491", "entry-492", "entry-493"), page)
        assertEquals(1, batches, "Pure @Cascade randomAccessStream.skip().take() must coalesce into 1 batch RPC")
    }

    @Test
    fun `16 - every cascadeLeaf is automatically memoized per request context like Haxl DataCache`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "AutoDataCacheLeafService.kt",
            sourceCode = """
                package test.review

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import java.util.concurrent.atomic.AtomicInteger

                class AutoDataCacheLeafService(
                    val fetchCalls: AtomicInteger = AtomicInteger(0),
                ) {
                    // No @Memoize annotation — automatic per-request DataCache!
                    private fun fetchUser(id: String): String = cascadeLeaf {
                        fetchCalls.incrementAndGet()
                        "user-${'$'}id"
                    }

                    @Cascade
                    fun loadBoth(id: String): Pair<String, String> {
                        val a = fetchUser(id)
                        val b = fetchUser(id)
                        return a to b
                    }

                    suspend fun runOnce(id: String): Pair<String, String> = cascade { loadBoth(id) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.review.AutoDataCacheLeafService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("user-42" to "user-42", invokeSuspendMethod(instance, "runOnce", String::class.java to "42"))
        val callsAfterFirst = (cls.getMethod("getFetchCalls").invoke(instance) as AtomicInteger).get()
        assertEquals(1, callsAfterFirst, "Duplicate cascadeLeaf calls with same args in one request must hit DataCache")

        // Separate cascade { ... } request gets a fresh DataCache
        assertEquals("user-42" to "user-42", invokeSuspendMethod(instance, "runOnce", String::class.java to "42"))
        val callsAfterSecond = (cls.getMethod("getFetchCalls").invoke(instance) as AtomicInteger).get()
        assertEquals(2, callsAfterSecond, "A new cascade { ... } request must use a fresh per-request DataCache")
    }
}
