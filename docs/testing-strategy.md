# Cascade Testing & Verification Strategy

Cascade uses a 6-layer verification stack (112 automated tests across `:cascade-runtime`, `:cascade-compiler`, and `:cascade-gradle-plugin`, plus a zero-`sorry` Lean 4 proof library). All modules compile with `allWarningsAsErrors = true` (`-Werror`).

## Verification Pyramid

| Layer | Tooling | Location | What It Proves / Catches |
| :--- | :--- | :--- | :--- |
| **1. Formal Proofs & Translation Validation** | Lean `4.36.0` (`cascade_verify` tactic) | `cascade-proof/CascadeProof.lean`, `CascadeLeanVerifyIrTest.kt` | Machine-checks Tier-1/2/3 hoisting soundness, monotonic latches, scheduling confluence (`heap_step_diamond`), `ValueGate` mutual exclusion & `finally`-scoped deadlock freedom, `BatchGroup` cancellation termination, `GatedEvictingLog` error draining, `MemoSlot` cancellation recovery, AB-BA deadlock freedom, Phase-1/Phase-2 variable data-race freedom, and `isApplicative` (zero post-suspension dynamic node declarations, zero dynamic Tier-3 `@Cascade` calls, and all demands accounted for). |
| **2. Compiler FIR & IR Integration** | In-process `K2JVMCompiler` (`CascadeCompilerTestHarness`) | `CascadeFirIntegrationTest`, `CascadeIrIntegrationTest`, `CascadeTier3IrIntegrationTest`, `CascadeEdgeCasesIrIntegrationTest`, `CascadeControlFlowAndErrorTest`, `CascadeNestedIntegrationTest`, `CascadeMemoizeIrIntegrationTest`, `CascadeBatchGroupIrIntegrationTest`, `CascadeErrorRecoveryIrTest` | Verifies FIR call-graph coloring and safety bans, end-to-end bytecode execution of lowered `@Cascade` functions, nested call chains, early returns, short-circuit `&&`/`?:`, loops, `try`/`catch` recovery, `@Memoize`, and `@BatchGroup`. |
| **3. Property-Based Testing** | Kotest Property `6.2.7` | `CascadeRuntimePropertyTest`, `CascadeCompilerPropertyTest`, `CascadeEdgeCaseRuntimeTest` | Verifies algebraic laws (`WarmStream` Functor `map`, Applicative `zip`, O(1) `skip` commutativity/additivity), uneven `zip`/`take` ticket cleanup + single-consumer window bound (`<= 1`), and semantic equivalence of compiled IR across randomized boolean/integer inputs. |
| **4. Concurrency Model Checking & Stress** | [JetBrains Lincheck](https://github.com/JetBrains/lincheck) `3.7` + `Dispatchers.Default` hammer | `CascadeConcurrencyTest` | Exhaustively explores JVM thread interleavings of `ValueGate`, `LazyValue`, and `MemoSlot` via `Lincheck.runConcurrentTest`, plus multi-threaded stress tests on `GatedEvictingLog` and `BatchGroupScheduler`. |
| **5. Error Recovery & Resilience** | JUnit Jupiter `6.1.3` + `kotlinx-coroutines-test` | `CascadeErrorRecoveryTest`, `CascadeEdgeCaseRuntimeTest`, `StallDetectionTest`, `ProductionFeaturesTest`, `CascadeAcceptanceTest` | Verifies sequential exception ordering, failure memoization, `BatchGroupScheduler` cancellation & partial-result isolation, `GatedEvictingLog` buffered-item drain before error, producer cancellation wakeup, `MemoSlot` cancellation eviction, AB-BA deadlock absence, and stall detection. |
| **6. Micro & Macro Benchmarks** | JUnit Jupiter + `ThreadMXBean` / GC heap telemetry | `CascadePerformanceBenchmarkTest` | Enforces first-principles latency, allocation, throughput, speedup, and retained-heap SLAs on JVM 25. |

## First-Principles Performance SLAs (JVM 25)

| Benchmark | SLA Goal | Measured Baseline |
| :--- | :--- | :--- |
| `LazyValue.await()` hot cache hit | `< 500 ns/op`, `< 128 B/op` | `73.4 ns/op`, `0.0 B/op` |
| `MemoSlot` hot cache hit | `< 1,000 ns/op`, `< 160 B/op` | `167.5 ns/op`, `48.0 B/op` |
| `WarmStream` `skip(99_990).take(10)` | `< 5 ms`, `10` fetches, `< 64 KB` | `0.674 ms`, `10` fetches, `30.1 KB` |
| `GatedEvictingLog` 50k items | `> 50k items/s`, `maxWin <= 1`, `< 8 MB` retained | `126,913 items/s`, `maxWin = 1`, `0.04 MB` |
| 8-node fan-out DAG (20 ms RPCs) | `< 65 ms`, `>= 3.0x` speedup | `22.7 ms` vs `165.1 ms` seq (`7.27x`) |
| 500 concurrent end-to-end graphs | `< 1,500 ms` (`> 300 req/s`), `< 16 MB` retained | `128.7 ms` (`3,886 req/s`), `0.12 MB` |

## TDD Workflow & Running Tests

All new features and bug fixes follow strict **Red-Green TDD**:
1. Write a failing test at the lowest appropriate layer (plus a Lean 4 theorem / `verifyIr` negative certificate if a protocol or IR invariant is affected).
2. Run the targeted test and confirm it fails for the expected reason.
3. Implement the minimal fix and confirm all tests pass under `-Werror`.

### Commands

```bash
# 1. Compile Lean 4 formal proof library (required once before running verifyIr tests)
lean -o cascade-proof/CascadeProof.olean cascade-proof/CascadeProof.lean

# 2. Run the full verification suite across all modules
./gradlew clean check

# 3. Run only Lean 4 verifyIr compiler tests
./gradlew :cascade-compiler:test --tests "*CascadeLeanVerifyIrTest*"

# 4. Run only Lincheck & concurrency tests
./gradlew :cascade-runtime:test --tests "*CascadeConcurrencyTest*"

# 5. Run micro & macro performance benchmarks with telemetry output
./gradlew :cascade-runtime:test --tests "*CascadePerformanceBenchmarkTest*" --info
```
