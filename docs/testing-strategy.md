# Cascade Testing & Verification Strategy

Cascade uses a 6-layer verification stack across `:cascade-runtime` (JVM, JS, Native), `:cascade-compiler`, `:cascade-gradle-plugin`, and `:cascade-example-petshop`, backed by a zero-`sorry` Lean 4 proof library. All modules compile with `allWarningsAsErrors = true` (`-Werror`) and `explicitApi()`.

## Verification Pyramid

| Layer | Tooling | Location | What It Proves / Catches |
| :--- | :--- | :--- | :--- |
| **1. Formal Proofs & Translation Validation** | Lean `4.36.0` (`pure_dag_verify` & `cascade_verify` tactics) | `cascade-proof/CascadeProof.lean`, `CascadeLeanVerifyIrTest.kt`, `CascadeIrVerifierExtractionTest.kt` | Machine-checks real extracted IR obligations (module call-graph acyclicity via rank witness, signature preservation, intra-function node DAG acyclicity, complete parallel prefetching, zero speculative untaken-branch/catch prefetch, `LazyProduct` bounds & multi-projection sibling pruning, `@Memoize` & implicit-leaf return coverage & key-tuple arity) with positive, extraction-assertion, and negative kernel-rejection tests, plus runtime protocol theorems (`GatedEvictingLog` read safety, clamped ticket registration, failure termination & zero-consumer discard, `TakeWarmStream` skip-take law, `BatchGroup` nullable-key resolution & cancellation termination, `LazyValue` confluence, `ValueGate` mutual exclusion, `MemoSlot` live-waiter cancellation recovery, AB-BA deadlock freedom). |
| **2. Compiler FIR & IR Integration** | In-process `K2JVMCompiler` (`CascadeCompilerTestHarness`) | `CascadeCompilerTest`, `CascadeFirRulesTest`, `CascadePureDagIrTest`, `CascadePureDagReviewFixesTest`, `CascadeAuditFixesCompilerTest`, `CascadeCompilerSoundnessTest`, `CascadeDagExporterTest`, `CascadeLeanVerifyIrTest`, `CascadeIrVerifierExtractionTest` | Verifies FIR call-graph coloring (innermost-outward inline/non-inline boundaries & transitive overrides), safety bans (`suspend`/`inline`/`vararg`/override mismatch/swallowed `CancellationException`/typealiases), named argument resolution, end-to-end bytecode execution of pure `@Cascade` DAGs, `Unit` implicit returns, nested local `@Cascade` functions, non-inline/SAM lambda hoisting, `cascadeLeaf`, `LazyProduct` pruning & `init`-block preservation, dependent constructor defaults, lazy `if`/`when`/`try` (with domain catch unwrapping & fallthrough), dynamic loop/lambda keys, `cascadeMap`, `tapWithLazy`, `@Memoize`, and incremental static DAG JSON export. |
| **3. Property-Based Testing** | Kotest Property `6.2.7` | `CascadeRuntimePropertyTest`, `CascadeEdgeCaseRuntimeTest` | Verifies algebraic laws (`WarmStream` Functor `map`, Applicative `zip`, O(1) `skip`/`take` commutativity/additivity) and uneven `zip`/`take` ticket cleanup + single-consumer window bound (`<= 1`). |
| **4. Concurrency Model Checking & Stress** | [JetBrains Lincheck](https://github.com/JetBrains/lincheck) `3.7` + `Dispatchers.Default` hammer | `CascadeConcurrencyTest` | Explores JVM thread interleavings of `ValueGate`, `LazyValue`, `MemoSlot` (including owner cancellation + live waiter recovery), and `GatedEvictingLog` via `Lincheck.runConcurrentTest`, plus multi-threaded stress tests on `GatedEvictingLog` and `BatchGroupScheduler`. |
| **5. Error Recovery, Resilience & End-to-End** | JUnit Jupiter `6.1.3` + `kotlinx-coroutines-test` + Gradle TestKit | `CascadeErrorRecoveryTest`, `WarmStreamRobustnessTest`, `GraphContextRobustnessTest`, `CascadeAuditFixesRuntimeTest`, `CascadeRuntimeReviewFixesTest`, `CascadeEdgeCaseRuntimeTest`, `DeterministicBatchingTest`, `CascadeMultiplatformTest`, `StallDetectionTest`, `ProductionFeaturesTest`, `CascadeAcceptanceTest`, `CascadeProfilerTest`, `CascadeGradlePluginTest`, `PetShopExampleTest` | Verifies sequential exception ordering, failure memoization, `BatchGroupScheduler` nullable values, nested `BatchLoader` / `Dispatchers.IO` flushing & cancellation isolation, `GatedEvictingLog` failure termination / late registration / bounded multi-consumer buffer / producer cancellation, `TakeWarmStream.skip` saturating arithmetic, `MemoSlot` live-waiter cancellation recovery, AB-BA deadlock absence, stall detection, DAG diagram generation + XSS escaping + Gradle Configuration Cache, and the PetShop SSE showcase. |
| **6. Micro & Macro Benchmarks** | JUnit Jupiter + `ThreadMXBean` / GC heap telemetry | `CascadePerformanceBenchmarkTest` | Enforces first-principles latency, allocation, throughput, speedup, and retained-heap SLAs on JVM 25. |

## First-Principles Performance SLAs (JVM 25)

| Benchmark | SLA Goal |
| :--- | :--- |
| `LazyValue.await()` hot cache hit | `< 500 ns/op`, `< 128 B/op` |
| `MemoSlot` hot cache hit | `< 1,000 ns/op`, `< 160 B/op` |
| `WarmStream` `skip(99_990).take(10)` | `< 5 ms`, `10` fetches, `< 64 KB` |
| `GatedEvictingLog` 50k items | `> 50k items/s`, `maxWin <= 1`, `< 8 MB` retained |
| 8-node fan-out DAG (20 ms RPCs) | `< 65 ms`, `>= 3.0x` speedup |
| 500 concurrent end-to-end graphs | `< 1,500 ms` (`> 300 req/s`), `< 16 MB` retained |

## TDD Workflow & Running Tests

All new features and bug fixes follow strict **Red-Green TDD**:
1. Write a failing test at the lowest appropriate layer (plus a Lean 4 theorem / `verifyIr` negative certificate if a protocol or IR invariant is affected).
2. Run the targeted test and confirm it fails for the expected reason.
3. Implement the minimal fix and confirm all tests pass under `-Werror`.

### Commands

```bash
# 1. Run the full verification suite across all modules and targets (compiles CascadeProof.olean automatically via :cascade-compiler:compileLeanProof)
./gradlew clean check

# 2. Generate JaCoCo coverage reports across runtime, compiler, and Gradle plugin
./gradlew -Pcascade.coverage=true jacocoTestReport

# 3. Run only Lean 4 verifyIr compiler tests
./gradlew :cascade-compiler:test --tests "*CascadeLeanVerifyIrTest*"

# 4. Run only Lincheck & concurrency tests
./gradlew :cascade-runtime:jvmTest --tests "*CascadeConcurrencyTest*"

# 5. Run micro & macro performance benchmarks with telemetry output
./gradlew :cascade-runtime:jvmTest --tests "*CascadePerformanceBenchmarkTest*" --info
```
