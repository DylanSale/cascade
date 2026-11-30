# Cascade

Standalone Kotlin Multiplatform K2 compiler plugin and coroutine runtime that transforms sequential Kotlin syntax into a pull-based, lazily evaluated, proactively parallel Applicative Directed Acyclic Graph (DAG).

## Targets

- **JVM** (`JVM_21` bytecode built with JVM 25 toolchain)
- **iOS / Native** (`iosArm64`, `iosSimulatorArm64`, `iosX64`, `linuxX64` sharing `nativeMain`)
- **JS** (`js { nodejs() }` via Kotlin/JS IR)

## Toolchain

- **Gradle**: `9.9.3` (wrapper included)
- **Kotlin**: `2.4.21` (K2 Multiplatform FIR + IR)
- **JVM Toolchain**: `25` (emitting `JVM_21` bytecode for JVM consumers)
- **Kotlinx Coroutines**: `1.11.0`
- **JUnit Jupiter**: `6.1.3`
- **Kotest Property**: `6.2.7`
- **Lean**: `4.36.0` (formal verification, concurrency soundness & `verifyIr` translation validation)
- **Lincheck**: `3.7` (JVM interleaving model checking on JUnit 6 + JVM 25)

## Modules

- **`:cascade-runtime`** *(Kotlin Multiplatform)*: Core annotations (`@Cascade`, `@Memoize`, `@BatchGroup`), `GraphContext`, `LazyValue<T>`, `ValueGate<T>`, `WarmStream<T>`, `GatedEvictingLog<T>`, `StreamCursor<T>`, `RandomAccessSource<T>`, `SideTap`, deterministic quiescent-round `BatchGroupScheduler` + single-key `BatchLoader<K, V>`, `CascadeProfiler` (CPM critical-path/slack/drag + Perfetto JSON export), `CascadeStackTrace`, stall detection watchdog, and `cascade { ... }` / `cascadeProfiled { ... }` entry point DSLs.
- **`:cascade-compiler`**: Kotlin K2 compiler plugin (`CascadePluginRegistrar`) featuring:
  - **FIR Checkers**: `FirCascadeCallChecker` (`@Cascade` call-graph coloring + custom `@Cascade` helpers) and `FirCascadeSafetyChecker` (bans swallowing `CancellationException`, raw `withTimeout`, `Flow.toList()`, non-`suspend` `@Cascade`, malformed `@BatchGroup`, recursion/mutual recursion, callable references, and monadic/dynamic Tier-3 node declarations or `@Cascade` calls).
  - **Pure Non-Suspending DAG Lowering (`CascadePureDagLowering`)**: Rewrites non-suspending `@Cascade` functions (and implicit non-public `= cascadeLeaf { ... }` leaves) to implicit `LazyValue<T>` signatures with hidden `$context`/`$key`, auto-inferred locations, per-field lazy `Pair`/`Triple`/`data class` projection (`LazyProduct`), pure `@Memoize`, and cross-module stub patching (see `docs/pure-dag-spec.md`).
  - **IR Lowering**: `CascadeSignatureLowering` (intrinsic `$context` & `$key` injection), `CascadeDemandHoister` (Tier-1 unconditional prefetch hoisting, Tier-2 loop-invariant conditional hoisting with single-evaluation condition caching, Tier-3 `ValueGate` reservation + monotonic latch early-prefetch injection + `else`/`finally` buffer flush), `CascadeMemoizeLowering` (per-request `@Memoize` slot caching), and `CascadeBatchGroupLowering` (automatic `@BatchGroup` coalescing).
  - **Formal Translation Validation (`verifyIr`)**: `CascadeIrVerifier` snapshots each `@Cascade` function before and after IR lowering, emits a Lean 4 proof obligation, and invokes Lean 4 with the `cascade_verify` tactic to machine-check functional equivalence at compile time.
- **`:cascade-gradle-plugin`**: Gradle plugin (`id("com.mindphunk.cascade")`) implementing `KotlinCompilerPluginSupportPlugin` across JVM, JS, iOS/Native, and Common KMP targets, exposing `cascade { verifyIr.set(true) }`.
- **`:cascade-example-petshop`**: End-to-end Pet Shop catalog SSE streaming & hydration example compiled with `:cascade-compiler`, demonstrating O(1) `WarmStream` pagination (`skip`/`take`), lazy `tapWith` telemetry pruning, `@Memoize` FX rate deduplication, Tier-1/Tier-2 hoisting, deterministic `BatchLoader` coalescing, and live `/pets/stream` (SSE) + `/pets/profile.json` (Perfetto) endpoints (`./gradlew :cascade-example-petshop:run`).
- **`cascade-proof/`**: Standalone Lean 4 (`4.36.0`) formalization (`CascadeProof.lean`) proving soundness of Tier-1/2/3 demand hoisting, monotonic latches, `GatedEvictingLog` memory safety, and the `verifyLowering_sound` decision procedure (`cascade_verify` tactic) with zero `sorry`s.

## Verification

All modules compile with `allWarningsAsErrors = true` and include cross-platform (`commonTest` on JVM, JS Node, and Linux Native), JVM concurrency/Lincheck/benchmark, compiler IR integration, and Lean 4 `verifyIr` translation-validation tests:

```bash
# Build the Lean 4 proof library (required once before running verifyIr=true)
lean -o cascade-proof/CascadeProof.olean cascade-proof/CascadeProof.lean

# Run the full Gradle verification suite across JVM, JS, Native, and Spotless
./gradlew clean check
```

To enable Lean 4 translation validation in a downstream Gradle project:

```kotlin
cascade {
    verifyIr.set(true)
    leanProofDir.set(file("cascade-proof").absolutePath)
}
```

To publish locally for downstream projects:

```bash
./gradlew publishToMavenLocal
```
