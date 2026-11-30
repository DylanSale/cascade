# Cascade

Standalone Kotlin Multiplatform K2 compiler plugin and coroutine runtime that transforms sequential non-suspending Kotlin syntax into a pull-based, lazily evaluated, proactively parallel Applicative Directed Acyclic Graph (DAG).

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

- **`:cascade-runtime`** *(Kotlin Multiplatform)*: Core annotations (`@Cascade`, `@Memoize`), `GraphContext`, `LazyValue<T>`, `LazyProduct`, `ValueGate<T>`, `WarmStream<T>`, `GatedEvictingLog<T>`, `StreamCursor<T>`, `RandomAccessSource<T>`, `SideTap`, deterministic quiescent-round `BatchGroupScheduler` + single-key `BatchLoader<K, V>`, `CascadeProfiler` (CPM critical-path/slack/drag + Perfetto JSON export), `CascadeStackTrace`, stall detection watchdog, and `cascade { ... }` / `cascadeProfiled { ... }` entry point DSLs.
- **`:cascade-compiler`**: Kotlin K2 compiler plugin (`CascadePluginRegistrar`) featuring:
  - **FIR Checkers**: `FirCascadeCallChecker` (`@Cascade` call-graph coloring + `cascade`/`cascadeProfiled`/`cascadeWithContext` entry points) and `FirCascadeSafetyChecker` (bans `suspend @Cascade`, non-expression-body `cascadeLeaf { ... }`, missing `@Cascade` on public/protected `= cascadeLeaf { ... }`, swallowing `CancellationException`, raw `withTimeout`, `Flow.toList()`, recursion/mutual recursion, and callable references to `@Cascade` functions).
  - **Pure Non-Suspending DAG Lowering (`CascadePureDagLowering`)**: Single unified IR pass that rewrites non-suspending `@Cascade` functions (and implicit non-public `= cascadeLeaf { ... }` leaves) to implicit `LazyValue<T>` parameters and return types with hidden `$context`/`$key`, auto-inferred `ClassName.funName` leaf locations, per-field lazy `Pair`/`Triple`/`data class` projection (`LazyProduct`), pure `@Memoize` (`memoizeLazyValue`), `cascadeMap`/`tapWithLazy`, and cross-module stub patching (see `docs/pure-dag-spec.md`).
  - **Compile-Time DAG Export (`CascadeDagExporter`)**: Exports static `@Cascade` DAG nodes, edges (`conditional`, `fanOut`), and source file/line metadata to JSON when `dagOutputDir` is configured.
  - **Formal Translation Validation (`verifyIr`)**: `CascadeIrVerifier` checks every lowered pure `@Cascade` function in the module and invokes Lean 4 (`cascade_verify`) to machine-check the generated proof certificate at compile time.
- **`:cascade-gradle-plugin`**: Gradle plugin (`id("com.mindphunk.cascade")`) implementing `KotlinCompilerPluginSupportPlugin` across JVM, JS, iOS/Native, and Common KMP targets, exposing `cascade { ... }` and registering the **`cascadeDagDiagram`** Gradle task to render interactive HTML SVG (`build/reports/cascade-dag/cascade-dag.html`), Mermaid (`cascade-dag.mmd`), and merged JSON (`cascade-dag.json`) DAG diagrams with clickable source code links for every node.
- **`:cascade-example-petshop`**: End-to-end 100% pure non-suspending `@Cascade` Pet Shop catalog SSE streaming & hydration example compiled with `:cascade-compiler`, demonstrating O(1) `WarmStream` pagination (`skip`/`take`), lazy `tapWithLazy` telemetry pruning, `@Memoize` FX rate deduplication, `cascadeMap` fan-out, deterministic `BatchLoader` coalescing, and live `/pets/stream` (SSE) + `/pets/profile.json` (Perfetto) endpoints (`./gradlew :cascade-example-petshop:run`).
- **`cascade-proof/`**: Standalone Lean 4 (`4.36.0`) formalization (`CascadeProof.lean`) proving soundness of demand hoisting, monotonic latches, `GatedEvictingLog` memory safety, `LazyProduct` sibling pruning (`lazy_product_projection_prunes_siblings`), pure `@Memoize` deduplication (`pure_dag_memo_deduplicates`), and the `verifyLowering_sound` decision procedure (`cascade_verify` tactic) with zero `sorry`s.

## DAG Diagram Task

Applying `id("com.mindphunk.cascade")` automatically registers the `cascadeDagDiagram` task (under the `documentation` group):

```bash
./gradlew cascadeDagDiagram
```

This compiles your project's main sources and writes:
- `build/reports/cascade-dag/cascade-dag.html` — offline interactive SVG DAG with clickable source links (`file://`, IntelliJ `idea://`, VS Code `vscode://`, or custom URL template) and a searchable node index.
- `build/reports/cascade-dag/cascade-dag.mmd` — Mermaid `flowchart TD` diagram with `click` links for every node.
- `build/reports/cascade-dag/cascade-dag.json` — merged graph metadata.

Customize source links (for example, to point to GitHub or IntelliJ):

```kotlin
cascade {
    sourceLinkTemplate = "https://github.com/your-org/your-repo/blob/main/{path}#L{line}"
    // or: "idea://open?file={absPath}&line={line}"
}
```

## Verification

All modules compile with `allWarningsAsErrors = true` and include cross-platform (`commonTest` on JVM, JS Node, and Linux Native), JVM concurrency/Lincheck/benchmark, compiler IR integration, Gradle plugin, and Lean 4 `verifyIr` translation-validation tests:

```bash
# Build the Lean 4 proof library (required once before running verifyIr=true)
lean -o cascade-proof/CascadeProof.olean cascade-proof/CascadeProof.lean

# Run the full Gradle verification suite across JVM, JS, Native, and Spotless
./gradlew clean check
```

To enable Lean 4 translation validation in a downstream Gradle project:

```kotlin
cascade {
    verifyIr = true
    leanProofDir = file("cascade-proof").absolutePath
}
```

To publish locally for downstream projects:

```bash
./gradlew publishToMavenLocal
```
