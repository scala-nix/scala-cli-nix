# ADR 0001: Offline sbt Support in `scala-cli-nix`

- **Status:** Accepted
- **Date:** 2026-12-02
- **Scope:** `scn lock-sbt`, `scn init` for sbt builds, lockfile `version = 9` (`kind = "sbt"`), `buildSbtApp` / `buildSbtApps` in [lib.nix](../../lib.nix), CLI implementation in [cli/scala-cli-nix.scala](../../cli/scala-cli-nix.scala)

---

## Context

`scala-cli-nix` packages Scala projects with per-artifact Nix fixed-output derivation (FOD) granularity using a two-phase model:

1. **Lock phase** (outside Nix, with network): discover sources and resolve every artifact (JARs, POMs, parent POMs, imported BOMs, evicted POMs) into `scala.lock.json` with URLs and SHA-256 hashes.
2. **Build phase** (inside the Nix sandbox, no network): materialize an offline Coursier cache from the FODs and compile/package the application.

For `scala-cli` projects, `scala-cli-nix` drives compilation directly. For **sbt** projects, reimplementing an arbitrary `build.sbt` (plugins, custom tasks, source generators, multi-module dependency graphs, eviction rules, `excludeDependencies`, `dependencyOverrides`) in Nix is not tractable. At the same time, sbt projects need to work across both **sbt 1.x** (Scala 2.12 meta-build) and **sbt 2.x** (Scala 3 meta-build, disk task caching, `VirtualFileRef` paths) while preserving:

- Per-artifact FOD caching (no monolithic vendor-tarball FODs that invalidate on every dependency bump).
- Cross-project sharing of the sbt toolchain in the Nix store.
- Exact runtime classpath parity with `sbt stage` / `sbt run`.
- Pure offline execution inside the Nix sandbox.

Initial sbt support (commits `520a209`–`a9b83ac`) proved the toolchain and sandbox execution model on `examples/sbt`, `examples/sbt-multi`, and `smellar`. Packaging a larger real-world sbt 2.1.0 / Scala 3.9.0 build (Horizon: 15 modules, `sbt-scalafix`, `sbt-scalafmt`, `sbt-native-packager`, `smithy4s-sbt-codegen`) exposed three structural weaknesses in trying to externally reconstruct sbt's resolutions and classpaths, plus two follow-up gaps around codegen inputs and custom scopes. This ADR records the resulting architecture as a whole.

---

## Architecture Overview

```text
Lock phase (network, host)                      Build phase (offline Nix sandbox)
──────────────────────────                      ─────────────────────────────────
scn lock-sbt                                    buildSbtApp / buildSbtApps
  │                                               │
  ├─► inject temporary scn-manifest.sbt           ├─► prepareSbtSources
  │   run: sbt --server -no-colors -batch         │     root *.sbt, project/, sources,
  │        scnManifest                            │     resourceDirs, extraSourceDirs
  │   reads:                                      │     (drops target/)
  │     • modules, sources, resourceDirs          │
  │     • libraryDependencies (by scope)          ├─► mkSbtToolchain (shared by sbt+boot Scala)
  │     • packageBin / artifactPath               │     • sbt-launch-<ver>.jar
  │     • appConfiguration boot layout            │     • sbt-boot-<ver>-<bootScala>
  │     • pluginData.report (ModuleReport         │     • sbt-coursier-<ver>-<bootScala>
  │       + resolved artifact files)              │
  │     • csrCacheDirectory                       ├─► mkSbtEnvSetup (cp -rs symlinks into $TMPDIR)
  │     • optional --scan-key expressions         │     layers: toolchain + module closure deps
  │                                               │             + plugins + extraDependencies
  ├─► lock plugins directly from Coursier cache   │
  │   (POM/Ivy/parent/BOM walk, fallback per cfg) ├─► inject scn-classpath.sbt
  ├─► resolve per-module main / custom / test     │   run: java <opts> -jar sbt-launch.jar
  ├─► resolve --scan-key extraDependencies        │        <m>/package ... scnRuntimeClasspath
  ├─► resolve sbt launcher, boot, scalaInstance,  │
  │   compilerBridge; match bootFiles by sha256   └─► installPhase
  │                                                     • copy closure packageBin jars
  └─► write scala.lock.json (v9, kind = "sbt")          • realpath $SCN_CLASSPATH_OUT → store paths
                                                          (+ copy unmanaged local jars)
                                                        • makeWrapper java -cp <mods>:<sbt cp> <main>
```

The central design principle of this rework is: **the lockfile's job is to populate the offline Coursier cache; sbt itself remains the source of truth for resolved plugin artifacts, compilation, and the runtime classpath.**

---

## Key Design Decisions

### D1. Run real sbt inside the sandbox with a locked, shared toolchain

**Decision:** Exec the locked `sbt-launch-<sbtVersion>.jar` inside the sandbox against a two-derivation project-independent toolchain (`mkSbtToolchain`), populated via `cp -rs` symlinks into writable `$TMPDIR` directories with `-Dsbt.offline=true`.

**Details:**
- **Launcher:** Lock-time `scn lock-sbt` shells out to `SCALA_CLI_NIX_SBT` (`pkgs.sbt` on the Nix wrapper, or `sbt` on `PATH`) to bootstrap whatever `project/build.properties` requests. Sandbox builds never use `pkgs.sbt` because nixpkgs' launcher is tied to its embedded Scala bootstrap version and attempts network downloads for other sbt versions.
- **Boot layout from the launcher:** `scnManifest` reads `appConfiguration.value.provider` (`scalaProvider.jars` for `lib/` and `mainClasspath` for sbt's app jars) relative to `bootDirectory`. `computeSbtLock` pairs each boot file to a resolved Maven URL by **content SHA-256**, recording `{ path, url, sha256 }` in `sbt.bootFiles`.
  - We never derive boot filenames from Maven coordinates: sbt 1 uses unversioned `scala-library.jar`/`scala-compiler.jar`/`scala-reflect.jar`, while sbt 2 uses versioned Scala 3 JAR names alongside an unversioned `scala-library.jar`.
  - `bootFiles` holds only the launcher's resolved winners (any evicted/duplicate jar in the boot directory triggers **sbt#4955**), while `bootCoursierCache` holds the full transitive closure with POMs for sbt's offline resolution.
- **Shared derivations:** `mkSbtToolchain` creates `sbt-boot-<sbtVersion>-<scalaBootVersion>` and `sbt-coursier-<sbtVersion>-<scalaBootVersion>` (`bootCoursierCache` ∪ `scalaInstance` ∪ `compilerBridge`). `scalaVersions` includes both every module's `scalaVersion` and `scalaBootVersion` (critical on sbt 2 where sbt's own Scala is Scala 3). Nothing project-specific enters these derivations, so projects on the same sbt + Scala versions share store paths and source edits never rebuild them.
- **Writable views:** `mkSbtEnvSetup` uses `cp -rs --no-preserve=mode` to materialize symlink trees for `SBT_BOOT` and `COURSIER_CACHE` in `$TMPDIR` (sbt writes compiled compiler bridges and lockfiles into both) and sets `HOME=$TMPDIR/home`.

**Alternatives considered:**
- Reimplementing sbt's build graph and running `scalac` directly: breaks on plugins, source generators, and arbitrary Scala build logic.
- Running `pkgs.sbt` in the sandbox: fails whenever `build.properties` differs from nixpkgs' sbt version.

---

### D2. Single-invocation manifest extraction (`scnManifest`) for sbt 1 and sbt 2

**Decision:** Inject one temporary `scn-manifest.sbt` in the project root, run `sbt --server -no-colors -batch scnManifest`, parse sentinel-delimited hand-rolled JSON (`##SCN_MANIFEST_BEGIN##` / `##SCN_MANIFEST_END##`), and delete the file in a `guarantee` block.

**Details:**
- Uses `ScopeFilter(inAnyProject)` + `.all(...)` to inspect every project in a single sbt startup (including sbt's synthesized aggregate root, if any).
- Sets `scnManifest / aggregate := false`. sbt 2 applies a root `.sbt` file's bare settings to every subproject, so without it an aggregating root runs one copy of the task per subproject in parallel and their sentinel blocks interleave on stdout. The block is also emitted in a single `println`.
- Reads `Compile / unmanagedSources` (not `sources`, which includes generated files under `target/`), `unmanagedResourceDirectories`, `Compile / packageBin / artifactPath`, `Compile / mainClass`, `libraryDependencies`, and `thisProject` (`dependsOn`).
- Normalizes paths via `fileConverter.value` (`realPath`), handling both sbt 1's `java.io.File` and sbt 2's `xsbti.VirtualFileRef` (`${OUT}/...`) without hardcoding sbt 2's output directory layout.
- Resolves cross-versioned artifact names via sbt's own `CrossVersion(m.crossVersion, sv, sbv).map(_(m.name)).getOrElse(m.name)` rather than matching only `Binary`/`Full`, so `CrossVersion.for3Use2_13`, `binaryWith`, `constant`, and `patch` resolve accurately.

**Alternatives considered:**
- Pulling a JSON library into the meta-build: adds meta-build resolution overhead and version conflicts.
- Navigating the meta-build with `reload plugins` / `reload return`: removed in sbt 2.

---

### D3. Lock meta-build plugins directly from `ModuleReport.artifacts`

**Decision:** Read each configuration's non-evicted `ModuleReport`s from `Project.extract(state).currentUnit.unit.plugins.pluginData.report` together with their resolved local artifact paths (`ModuleReport.artifacts`) and sbt's `csrCacheDirectory`. Map cached files back to their `http(s)://` URLs via `urlForCachePathIn` and pass them directly into `collectEntriesFromFiles(..., keepDeclaredJars = false)`. Fall back to per-configuration forced Coursier resolution only for modules with no artifact files (e.g. POM-only aggregators) or non-boot files outside the Coursier cache.

**Rationale:**
- **Multi-configuration version collisions:** `pluginData.report` spans all meta-build configurations. In Horizon, `compile`/`runtime`/`test` resolved `io.get-coursier:interface:1.0.30` (via `sbt-scalafix`) while `zinc-tool`/`scala-repl-tool` resolved `1.0.29-M4` (sbt's own tool config). Flattening `allModules` into a single `fetchArtifactsForced` pass overwrote one version with the other, leaving the `1.0.30` JAR missing offline.
- **Exact fidelity & zero redundant plugin fetches:** Because sbt just downloaded the meta-build into the Coursier cache when loading `project/`, reading `ModuleReport.artifacts` directly locks the exact JARs sbt resolved across every configuration — automatically preserving custom `resolvers` declared in `project/plugins.sbt`, Ivy-layout plugin repositories (with sibling `../ivys/ivy.xml` locking via `findIvyXmlForJarIn`), classifiers, and plugin-level exclusions/overrides.
- **Complete offline metadata without JAR bloat:** `collectEntriesFromFiles` walks the Coursier cache for each JAR's sibling `.pom` (or `ivy.xml`), parent POMs, imported BOMs, and declared/evicted POMs. Passing `keepDeclaredJars = false` keeps every winner JAR from `pluginData.report` and every declared/evicted POM, while preventing `collectDeclaredPoms` from adding unrequested declared JARs for coordinates already satisfied by `bootDirectory` (which trimmed ~400 lines of unused JARs from `examples/sbt-multi/scala.lock.json`).
- **Safe fallback:** Files under `bootDirectory` are ignored (already in `sbt.bootFiles` / `bootCoursierCache`). If any configuration has an uncovered/POM-only module, `partitionPluginConfigs` passes only the uncovered modules as roots to `fetchArtifactsForced` while forcing that configuration's full version map, so cached custom-repo plugins are never re-fetched from Maven Central.

**Alternatives considered:**
- *Round-robin multi-pass forced resolution* (provisional fix): combines versions from unrelated configurations into artificial passes and misses custom plugin resolvers / classifiers / Ivy layouts.
- *Per-configuration forced Coursier passes*: faithful to sbt's configurations, but still does redundant Coursier fetches and fails on custom plugin `resolvers`, Ivy-layout plugins, and non-default classifiers.

---

### D4. Isolate per-module and custom-configuration resolutions

**Decision:** Classify each `ModuleID`'s semicolon-separated `configurations` in `scnManifest` into:
1. Standard main scopes (`None`, `""`, `compile`, `runtime`, `default`, `provided`, `optional`, `compile-internal`, `runtime-internal`),
2. Test scopes (`test*`), and
3. Custom configurations (anything else, e.g. `% Smithy4s`, `% Protobuf`), grouped by configuration name under `customDependencies`.

In `computeSbtLock`, resolve each module's main scope, each custom configuration separately (merged into `moduleLock.libraryDependencies` for the offline cache), and `main ∪ test` separately.

**Rationale:**
- Two modules in a multi-module build can legitimately land on different winning versions of a library, and sbt's `update` resolves every configuration of a project in one go — so `sbtModuleAllDeps` layers both `libraryDependencies` and `test.libraryDependencies` into the build cache even when only packaging main code.
- Previously, `% Smithy4s` deps were lumped into main scope (`isTestScope` only checked `test*`). Even though D6 keeps them off the runtime classpath, resolving `Compile` and `% Smithy4s` in the same Coursier pass risked cross-scope version evictions leaving one scope's JAR missing from the offline cache. Separate per-custom-scope passes eliminate that risk without changing the lockfile schema.

---

### D5. Opt-in task-time dependency scanning (`--scan-key` / `--clear-scan-keys`)

**Decision:** Support repeatable `--scan-key '<sbt key expr>'` (and `--clear-scan-keys`) on `scn lock-sbt` to lock dependencies resolved by plugins outside any module's `update`.

**Details:**
- Each key expression is written as in `build.sbt` without a project (e.g. `'Compile / smithy4sAllExternalDependencies'`) and must evaluate to `Seq[ModuleID]`.
- `sbtScanKeysSbt` splices each key into `scn-manifest.sbt` (using a raw non-interpolated string so JSON backslash escapes are preserved) and evaluates it per project only where `Project.extract(state).getOpt(ref / key).isDefined`. (`ScopeFilter(inAnyProject)` with `.all` throws `RuntimeUndefined` on projects that don't enable the plugin.) Per-project evaluation also supplies each project's own `scalaVersion`/`scalaBinaryVersion` to `CrossVersion`.
- The resolved closure is written to top-level `extraDependencies` (cache-only in `lib.nix`, layered into both app and test builds, never on a runtime classpath).
- `scanKeys` are persisted in `scala.lock.json` so a plain `scn lock-sbt` re-scans them; passing `--scan-key` replaces the list, `--clear-scan-keys` resets it to `[]`, and combining both is rejected.
- Both `scanKeys` and `extraDependencies` default to `[]` in `lib.nix`, keeping lockfile version at 9.

**Trade-offs & scope ceiling:**
- Keeps `lock-sbt` fast (no full build/codegen execution required at lock time), at the cost of manual per-plugin configuration and requiring the plugin to expose a `Seq[ModuleID]` key. Plugins that resolve tools internally without exposing one (e.g. `scalafmt` reading `.scalafmt.conf` or `protoc`) do not fit this shape.

---

### D6. Read the runtime classpath directly from sbt inside the sandbox

**Decision:** Ask sbt for `LocalProject("<module>") / Runtime / fullClasspath` inside the sandbox during `buildPhase` rather than reconstructing a classpath from the lockfile's per-module `libraryDependencies`.

**Details:**
- `buildSbtAppImpl` copies a generated `scn-classpath.sbt` defining `@transient val scnRuntimeClasspath` under `Global /` (required on sbt 1 where root `.sbt` files only scope to the root project; `@transient` prevents sbt 2 from caching the task to disk) and runs `<closure>/package scnRuntimeClasspath` in a single sbt invocation.
- `scnRuntimeClasspath` writes one newline-terminated path per classpath entry to `$SCN_CLASSPATH_OUT` (newline after every line because bash `read` drops an unterminated final line).
- In `installPhase`:
  1. Each closure module's `packageBin` is copied to `$out/share/${pname}/${m}.jar` and placed first on the classpath (`moduleJarPaths`).
  2. Each entry in `$SCN_CLASSPATH_OUT` is checked with `[ -e "$entry" ] || continue` (sbt's `fullClasspath` can reference uncreated `classes` or `resource_managed` dirs for empty/aggregate modules, which would abort `realpath` under `set -e`).
  3. Entries whose `realpath` resolves inside `${builtins.storeDir}/*` (symlink chains through `$COURSIER_CACHE` / `$SBT_BOOT`) are appended in sbt's exact order.
  4. Regular `.jar` files outside the store that are not one of the closure's own `packageBin` jars (e.g. unmanaged `lib/*.jar`) are copied into `$out/share/${pname}/unmanaged/<idx>-<basename>` and appended in sbt's order.
  5. Directory entries outside the store (the closure's compiled `classes` dirs) are skipped since `moduleJarPaths` carries them.

**Rationale:**
- Unioning per-module lockfile entries produced 724 JARs on Horizon (duplicate versions across modules, declared-only JARs, test JARs despite `excludeDependencies`, missing Scala 3.9.0 stdlib) sorted by URL so older versions shadowed newer ones.
- Reading `Runtime / fullClasspath` yields the exact 162 external JARs that `sbt cli/stage` ships, respects `excludeDependencies`, `dependencyOverrides`, and sbt eviction, and has a major Nix bonus: because only the resolved runtime store paths appear in the wrapper script, Nix's runtime dependency closure drops from ~724 cached JARs to the actual 162.

---

### D7. Fine-grained source filtering with declarative `extraSourceDirs`

**Decision:** Keep `prepareSbtSources` strict (root `*.sbt`, `project/`, locked `sources`, `resourceDirs`, dropping all `target/` dirs) and add an optional `extraSourceDirs ? []` argument to `buildSbtApp` and `buildSbtApps` (merged into `resourceDirs` after stripping leading `./` and trailing `/`, applied to both app and test builds).

**Rationale:**
- Codegen plugins like `smithy4s` (`src/main/smithy`) or `sbt-protoc` (`src/main/protobuf`) read inputs outside `unmanagedSources` and `unmanagedResourceDirectories`.
- Previously users had to replace `src` completely via `attrOverrides`, losing `prepareSbtSources`'s filtering and cache granularity. `extraSourceDirs` provides a clean declarative opt-in in `derivation.nix` without lockfile churn.

---

### D8. Scaffold sbt projects from `scn init`, shaped by the manifest

**Decision:** A bare `scn init` in a directory with a `build.sbt` takes an sbt path: it runs the `lock-sbt` pipeline (`runSbtManifest` + `computeSbtLock`) and then writes `derivation.nix` and `flake.nix` around the lockfile. The builder is chosen from the modules that have a `Compile / mainClass`:

- exactly one → `buildSbtApp`, with `module = "<id>"` only when the lockfile holds more than one module (sbt's synthesized aggregate root counts, so most multi-project builds need it);
- several → `buildSbtApps`, so the flake exposes `packages.<system>.<id>` and no default;
- none → fail with the module list and the `Compile / mainClass` fix, writing nothing.

The generated flake is the scala-cli one with `pkgs.sbt` in the devShell. `init` accepts `--repository` / `--no-default-repositories` and hands them to the lock as `Repos`, like `lock-sbt`. When `scala.lock.json` already exists, `init` dispatches on its `kind` and re-runs `lock-sbt` (with the same repository flags) for `"sbt"`. `--scan-key` stays on `lock-sbt` only.

**Rationale:**
- Only the manifest knows which modules are runnable, so unlike the scala-cli path the lock has to run *before* scaffolding. It compiles the project once, which `lock-sbt` does anyway.
- Choosing the builder from the build's shape avoids generating a `derivation.nix` that throws on evaluation (`buildSbtApp` without `module` on a multi-module lockfile, or on a module with no main class).
- Repository flags have to be on `init` itself. If they only lived on `lock-sbt`, a build behind a private repository would have to be locked first, and the existing lockfile would then make `init` re-lock instead of scaffolding.
- Scan keys need knowledge of the build's plugins that a first-time user doesn't have yet, so they stay a follow-up `lock-sbt --scan-key` step. The keys persist in the lockfile, so later `init` or `lock-sbt` runs keep them.

---

## Lockfile Schema (`version = 9`, `kind = "sbt"`)

```json
{
  "version": 9,
  "kind": "sbt",
  "sources": ["app/src/main/scala/app/Main.scala"],
  "resourceDirs": ["core/src/main/resources"],
  "modules": {
    "app": {
      "scalaVersion": "3.3.4",
      "mainClass": "app.Main",
      "packageBin": "app/target/scala-3.3.4/example-sbt-multi-app_3-0.1.0.jar",
      "internalDependencies": ["core"],
      "libraryDependencies": [{ "url": "...", "sha256": "..." }],
      "test": {
        "sources": ["app/src/test/scala/app/MainTest.scala"],
        "resourceDirs": [],
        "libraryDependencies": [{ "url": "...", "sha256": "..." }]
      }
    }
  },
  "pluginDependencies": [{ "url": "...", "sha256": "..." }],
  "scanKeys": ["Compile / smithy4sAllExternalDependencies"],
  "extraDependencies": [{ "url": "...", "sha256": "..." }],
  "sbt": {
    "sbtVersion": "1.10.7",
    "scalaBootVersion": "2.12.20",
    "launcherJar": { "url": "...", "sha256": "..." },
    "bootFiles": [{ "path": "scala-2.12.20/lib/scala-library.jar", "url": "...", "sha256": "..." }],
    "bootCoursierCache": [{ "url": "...", "sha256": "..." }],
    "scalaInstance": [{ "url": "...", "sha256": "..." }],
    "compilerBridge": [{ "url": "...", "sha256": "..." }]
  }
}
```

---

## sbt 1 vs sbt 2 Compatibility & Pitfalls Reference

| Area | sbt 1 (`1.10.7`) | sbt 2 (`2.1.0`) | How `scala-cli-nix` handles both |
|---|---|---|---|
| Task key definitions | `TaskKey[T](...)` or `val` | Must be `val` declarations (key index built from `val`s) | Always use `@transient val k = taskKey[...]` |
| Top-level statements in `.sbt` | Allowed | Compile error | Declarations only |
| Task disk caching | None (`@transient` ignored) | Mandatory `HashWriter`; cached runs skip stdout | Annotate injected tasks with `@transient` |
| Thin client / server | Optional (`sbtn`) | Default (`sbtn` misses newly written `.sbt` files) | Always pass `--server` at lock time |
| Meta-build inspection | `reload plugins` exists | `reload plugins` removed | Read `pluginData.report` from the main build |
| Plugin coordinate names | Unsuffixed + `scalaVersion`/`sbtVersion` extra attributes | Suffixed (`name_sbt2_3`), no markers | Lock from `ModuleReport.artifacts`; require both markers for fallback coords |
| `packageBin / artifactPath` | `java.io.File` | `xsbti.VirtualFileRef` (`${OUT}/...`) | Convert via `fileConverter.value` (`realPath`) |
| Boot `lib/` layout | Unversioned `scala-{library,compiler,reflect}.jar` | Versioned Scala 3 JARs + unversioned `scala-library.jar` | Record exact paths from `appConfiguration.value.provider`, pair by SHA-256 |
| Offline resolver mode | Needs `-Dsbt.offline=true` | Needs `-Dsbt.offline=true` | Pass `-Dsbt.offline=true`, `-Dsbt.color=false`, `-Dsbt.supershell=false`, `< /dev/null` |
| Empty `mkCacheDir` | Fails (builder creates no `$out`) | Same | Guard with `lib.optional (list != [])` |

---

## Consequences & Future Directions

### Positive
- Verified end-to-end on sbt 1.10.7 (`examples/sbt`, `examples/sbt-multi`) and sbt 2.1.0 (`smellar`, Horizon's 15-module build with `sbt-scalafix`, `sbt-scalafmt`, `sbt-native-packager`, and `smithy4s`).
- Exact runtime classpath parity with `sbt stage` and minimal Nix runtime closures.
- Zero redundant plugin Coursier fetches, clean multi-configuration plugin handling, and smaller `pluginDependencies` lock sections.
- Lockfile version remains 9 with full backward compatibility (`scanKeys`, `extraDependencies`, and `customDependencies` are all optional).

### Known Limitations & Next Steps
- **Module dependencies still re-resolve externally:** Normal module `libraryDependencies` are still re-resolved by Coursier from declared `ModuleID`s in `computeSbtLock`. Extending D3's approach — locking normal modules directly from each project's `update` `UpdateReport` (`ModuleReport.artifacts`) — would eliminate custom `resolvers` duplication (`--repository`), classifier gaps, and any remaining drift between sbt's `update` and `lock-sbt`.
- **Task-time downloads without a `Seq[ModuleID]` key:** Plugins that download tools or artifacts internally without exposing a `Seq[ModuleID]` key (e.g. `scalafmt` reading `.scalafmt.conf` or `protoc`) are not covered by `--scan-key`; supporting them generally would require capturing Coursier cache additions from a lock-time sbt task run.
- **`scn init <github-url>` for sbt:** local sbt projects are scaffolded (D8), but the GitHub-URL flavour of `init` still only handles scala-cli projects; an external sbt build needs its `derivation.nix` written by hand.
