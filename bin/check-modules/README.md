# `check_modules` (Blood)

Native, zero-dependency Metabase module-boundary pre-checker written in [Blood](https://blood-lang.org/) (`0.0.20`).

Matches the rules enforced by:
- `metabase.core.modules-test` (`dev/test/metabase/core/modules_test.clj`)
- `metabase.core.module-cycles-test` (`dev/test/metabase/core/module_cycles_test.clj`)
- `hooks.common.modules` (`.clj-kondo/src/hooks/common/modules.clj`)
- Module escape-hatch budgets in `.clj-kondo/config/modules/ratchets.edn`

> **Note:** Blood is pre-alpha (`0.0.20`). This tool is intended as an optional fast local pre-checker and benchmark prototype, not a replacement for the authoritative JVM CI checks.

## Checks implemented (19/19)

1. `all-modules-have-teams` (validates `:team` inheritance against `.github/team.json`)
2. `modules-sorted-by-name` (`enterprise/` modules last)
3. `module-api-sorted`
4. `module-uses-sorted` (`enterprise/` last)
5. `modules-config-up-to-date` (static + dynamic requires, `:as-alias`, prefix lists, `#?` / `#?@` reader conditionals, `:friends`, descendant API preservation, `metabase.config` ignored dummy deps)
6. `uses-references-must-be-namable` (nested `:module-exports` visibility, implicit `.rest` and `enterprise/X` exports)
7. `ns-prefixes` (valid `metabase.` / `metabase-enterprise.` prefix and uniqueness)
8. `nested-modules-have-declared-parents`
9. `module-exports-are-declared-direct-children`
10. `rest-modules-are-nested`
11. `do-not-use-rest-modules-in-other-modules`
12. `oss-namespaces-reach-enterprise-through-defenterprise`
13. `model-boundaries` (`:unknown-model`, `:not-exported`, `:not-imported`, `:bypass`, `:any`, `metabase.models.resolution` exemption, known/owned checks)
14. `model-config-not-stale` (`:model-exports` and `:model-imports` staleness, excluding `:bypass` callers)
15. `model-exports-sorted`
16. `model-imports-sorted`
17. `module-boundary-config-values-have-valid-types` (`:api`/`:uses`/`:friends`/model key EDN shapes)
18. `module-cycles` (Tarjan SCC vs `.clj-kondo/config/modules/cycle-clusters.edn`: merges with shortest-path chains, unnamed clusters with degree-based anchor proposals, left anchors, undeclared anchors; skipped when `ratchets.edn` has `{:disabled true}`)
19. `module-ratchets` (`:api-any`, `:friend-edges`, `:model-imports-bypass`, `:ns-prefixes`, `:uses-any` vs `.clj-kondo/config/modules/ratchets.edn`; supports `{:disabled true}`)

Plus a `--files` mode for instant single-file / pre-commit linting against `hooks.common.modules/usage-error` (honoring `:ignored-namespace-patterns` and inline `#_{:clj-kondo/ignore [:metabase/modules]}`).

## Build & Run

Requires [Blood](https://github.com/anomalyco/blood) (`0.0.20+`) and **Clang 16+** (Xcode Command Line Tools on macOS; Clang 16+ on Linux):

```sh
cd bin/check-modules
blood test
blood check && blood lint
blood build --release check_modules.main -o ./check_modules

# Full repo check (all 18 checks across ~2,576 Clojure files)
./check_modules --root ../.. --timing

# Fast pre-commit / changed-file check
./check_modules --root ../.. --timing --files src/metabase/actions/core.clj
```

## Benchmarks

Measured on Apple M4 Max (16 cores, 64 GB RAM), commit `30bcd5161ff` (247 modules, 2,576 `.clj`/`.cljc` source files, 667 KB standalone release binary). The closest like-for-like comparison is the warm-JVM test body (**156× faster** on macOS; ~300× on 32-thread Linux); cold CLI runs are ~930–1,000× slower due to JVM startup and Hawk test discovery.

| Tool / Command | Scope | Wall-clock | vs Blood (warm) | Peak RSS |
|---|---|---:|---:|---:|
| **`bin/check-modules/check_modules --root .`** (Blood, warm FS cache) | **All 18 checks, 2,576 files** | **38.8 ms** median (36.4 ms min) | **1× (this tool)** | **15.2 MB** |
| **`bin/check-modules/check_modules --root .`** (Blood, cold FS cache) | **All 18 checks, 2,576 files** | **82–142 ms** | 2.1–3.7× | **15.2 MB** |
| `./bin/mage modules-tree` (Babashka) | Reads `config.edn` only (no `.clj` scan) | 193.4 ms median | **5.0× slower** | 110 MB (7.2×) |
| `./bin/bb` `rewrite-clj` + `pmap` (Babashka floor) | Parse `config.edn` + 2,576 files only (0 checks) | 3,360 ms (3.36 s) | **86.6× slower** | 1,227 MB (80.9×) |
| `modules-test` + `module-cycles-test` (warm JVM, test body only) | Exact equivalent checks | 6,054 ms (6.05 s) | **156× slower** | 9,585 MB (632×) |
| `./bin/mage kondo-ratchets` (Babashka + `clj-kondo`) | Kondo + module ratchets | 16,050 ms (16.05 s) | **414× slower** | 1,241 MB (81.8×) |
| `clojure -X:... :only '[metabase.core.modules-test metabase.core.module-cycles-test]'` (cold CLI) | Exact equivalent checks | 36,060 ms (36.06 s) | **929× slower** | 9,585 MB (632×) |
| `clj-kondo --lint src enterprise/backend/src` (GraalVM native) | Full kondo lint (includes module hooks) | 36,190 ms (36.19 s) | **933× slower** | 2,830 MB (186×) |
| `./bin/mage project-tests modules` (after #91112) | Full `modules` suite (6 test namespaces) | 39,070 ms (39.07 s) | **1,007× slower** | 9,494 MB (626×) |
| `./bin/mage project-tests modules` (on `master` before #91112) | Full `modules` suite (6 test namespaces) | 55,670–57,170 ms (~56 s) | **~1,450× slower** | 10,102 MB (666×) |

Single-file incremental pre-commit check (`src/metabase/actions/core.clj`):

| Tool / Command | Scope | Wall-clock | vs Blood | Peak RSS |
|---|---|---:|---:|---:|
| **`bin/check-modules/check_modules --root . --files <file>`** (Blood) | **1 file (`hooks.common.modules`)** | **3.3 ms** median (2.9 ms min) | **1× (this tool)** | **3.1 MB** |
| `clj-kondo --lint <file>` (GraalVM native) | 1 file (full kondo lint) | 38.3 ms median | **11.6× slower** | 52.5 MB (16.7×) |

Reproduce with:

```sh
./bin/check-modules/bench.sh
INCLUDE_CLOJURE=1 ./bin/check-modules/bench.sh
```
