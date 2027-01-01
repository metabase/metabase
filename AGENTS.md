# Metabase Development Guide

## Do Not Edit `docs/` Alongside Code Changes

**NEVER** change files under `docs/` as part of a code change, even if the change makes the docs out of date.
A dedicated team of technical writers owns `docs/` and updates it. Edit `docs/` only when the task is
explicitly a documentation task. If your code change affects documented behavior, say so in your summary
or PR description so the writers can follow up.

Exception: engineers maintain `docs/developers-guide/`. Update it alongside code changes when needed, for
example the driver changelog for new driver multimethods or the API changelog for breaking API changes.

## Pushing and Pull Requests: Conserve CI resources

Every push to a branch with an open PR starts 100+ CI jobs.

- **Push only when you need CI feedback.** Batch your commits and push them together. Do not push each
  commit as you make it, and do not push small changes every hour or so.
- **Use the `ci:skip` label to push without CI.** With the label on the PR, a push starts no new test runs.
  Use it to share or back up work you don't need CI on yet. Remove the label when you want CI to run.
- **Keep the PR in draft until it is ready for review.** Human and AI reviewers review a PR once it leaves
  draft. Mark it ready only when you want their feedback.
- **Stack PRs with GitHub's native PR stacks, not by hand.** In a native stack, CI runs only on the bottom and
  top PRs. A self-managed stack, where each branch targets the one below it, runs CI on every PR, and a rebase
  cascade then pushes every branch and starts thousands of jobs.

# Skills

For detailed guidance on writing and reviewing code and documentation, see the skills in [.claude/skills/](.claude/skills/):

## Clojure

### clojure-mcp tools

- **[clojure-eval](.claude/skills/clojure-eval/SKILL.md)** - Always use this to evaluate Clojure code, **run tests**, and verify edits/compile. Prefer this over shell commands.
- **[clojure-write](.claude/skills/clojure-write/SKILL.md)** - Clojure/ClojureScript development with REPL-driven workflow and coding conventions
- **[clojure-review](.claude/skills/clojure-review/SKILL.md)** - Clojure/ClojureScript code review guidelines and style enforcement

### clojure-mcp-lite tools

- **clj-nrepl-eval** - This is another good mechanism for running Clojure code on an nrepl server.

### Models

- **[backend-model-rules](.claude/skills/backend-model-rules/SKILL.md)** - Where a rule about a model lives: hooks for what the row alone answers (no statements), bulk write functions in the model file for the rest, `mi/can-*?` for per-user rules
- **[backend-worktree-rules](.claude/skills/backend-worktree-rules/SKILL.md)** - Remote sync worktrees: which app DB tables get `worktree_id`, their composite foreign keys and per-worktree unique keys, and the `:hook/worktree-id` model trait
- **[permission-flags](.claude/skills/permission-flags/SKILL.md)** - Hard rule for backend and frontend: entities carry `can_*` flags computed by the function their endpoint checks; the frontend gates create controls on one `canCreate<X>` selector per entity, update and run controls on the entity's flags

### Application database

- **[app-db-migrations](.claude/skills/app-db-migrations/SKILL.md)** - Add, rewrite, test, run and roll back application-database (Liquibase) migrations: version-less changesets, lint rules, dev rollback by deployment

## TypeScript

- **[typescript-write](.claude/skills/typescript-write/SKILL.md)** - TypeScript/JavaScript development and best practices
- **[typescript-review](.claude/skills/typescript-review/SKILL.md)** - TypeScript/JavaScript code review guidelines

## Documentation

- **[metabase-docs](.claude/skills/metabase-docs/SKILL.md)** - Write, review, and fact-check documentation in Metabase style
- **[docs-diagram](.claude/skills/docs-diagram/SKILL.md)** - Draw or change a docs diagram, only when asked

## Serialization

- **[backend-serialization-rules](.claude/skills/backend-serialization-rules/SKILL.md)** - When stored data of an exported model changes: specs, external schemas, files of older releases, the test corpus
- **[serdes-workflow](.claude/skills/serdes-workflow/SKILL.md)** - Export, validate, and import Metabase content via serdes
- **[serdes-yaml-edit](.claude/skills/serdes-yaml-edit/SKILL.md)** - Edit exported YAML files with correct portable references

## Frontend

- **[analytics-events](.claude/skills/analytics-events/SKILL.md)** - Add product analytics events to track user interactions

**Important**: When working with frontend code, read [frontend/AGENTS.md](frontend/AGENTS.md) for project-specific guidelines on component preferences, styling, testing requirements, and available scripts.

## Running Backend Tests

If you do not have `clojure-eval` available to you or `clj-nrepl-eval`, do not fall back to `clj -X:dev:test` directly. Instead, use `./bin/test-agent`. It produces clean, plain-text output with no progress bars or ANSI codes.

```bash
./bin/test-agent :only '[metabase.foo-test]'              # run a namespace
./bin/test-agent :only '[metabase.foo-test/some-test]'    # run a single test
./bin/test-agent :only '[metabase.foo-test metabase.bar-test]'  # multiple namespaces
```

For module-scoped runs — useful when validating a branch's blast radius — pass `:module` (single) or `:modules` (vector) to scope tests to the module(s) the branch touched. The test runner resolves each module to its test directory through its `:ns-prefix`: `lib.schema` → `test/metabase/lib/schema`, `enterprise/foo` → `enterprise/backend/test/metabase_enterprise/foo` (see `metabase.test-runner/module-folders`).

```bash
./bin/test-agent :module enterprise/workspaces
./bin/test-agent :modules '[sql-parsing query-processor]'
# Driver tests: --drivers=LIST adds the driver aliases and sets DRIVERS=LIST in one step.
./bin/test-agent --drivers=mysql,h2,postgres :module enterprise/workspaces
# --drivers does not change the app DB. For code that reads the app DB (views, logging), start a
# container and pass the matching --app-db: postgres, mysql or mariadb mean -latest; or name one,
# e.g. --app-db=postgres-oldest after ./bin/mage start-db postgres oldest.
./bin/mage start-db postgres latest
./bin/test-agent --app-db=postgres :only '[metabase.foo-test]'
```

Once again, do not use `clj -X:dev:test` directly — its progress-bar output is hard to parse.

## Module Boundaries

The linter config at `.clj-kondo/config/modules/config.edn` records each module's `:api`, `:uses`,
`:model-exports`, and `:model-imports`. `metabase.core.modules-test` fails when it drifts from the source.

After **any** backend change that could shift module boundaries, regenerate it:

```bash
./bin/mage fix-modules-config
```

Changes that shift boundaries include: adding/removing/renaming a `src` namespace, adding or dropping a
cross-module `require` or `:model/X` reference, or creating a new module. When unsure, just run it — it is
a no-op (exits `unchanged`) when nothing drifted.

It piggybacks on a running dev nREPL (~5s) and auto-spawns a JVM if none is running (~15s). It only edits
the four generated keys; structural changes it can't safely make (a new module needs a human `:team`, or
modules need reordering) are printed as `WARNING:` lines for you to resolve by hand.

Run all repository-level checks, or one named suite:

```bash
./bin/mage project-tests
./bin/mage project-tests <backend|migrations|modules|ratchets>
```

### Nested modules

Module names form a tree: `lib.schema` is a child of `lib`. When OSS module `search` exists,
`enterprise/search` is its child. Run `./bin/mage modules-tree` to inspect the hierarchy, or add `--html` for an
interactive explorer with a dependency graph.

- Namespace ownership uses the most specific matching prefix. Declaring `lib.schema` assigns
  `metabase.lib.schema.*` to it without moving files. Use `:ns-prefix` when namespaces do not match the
  module name.
- Every cross-module dependency still requires `:uses`.
- A child may use an ancestor's internal namespaces. Parents, siblings, and unrelated modules must use the
  target's `:api`.
- Each `:module-exports` entry widens a nested module's visibility by one ancestor. Export every link to
  make it available everywhere. OSS module `X` exports its `enterprise/X` companion automatically.

### Code owners

Backend lines in `.github/CODEOWNERS` are generated by `./bin/mage update-codeowners` from the `:codeowners`
flag on modules in `.clj-kondo/config/modules/config.edn`. Change ownership there, not in the file.
Opt a module in only if its team can review every change there without becoming a bottleneck
for the other teams that touch it.

Hand-written backend lines are for exceptions, such as plugin code or a single file another team reviews
(`src/metabase/analytics/prometheus/metrics.clj`). Put them below the generated block's END marker.

## Global State: Use the Global System

Don't add new process-wide mutable state, or a running resource, as a `defonce` atom, a `delay` or a dynamic var.
Leave existing ones alone unless the task is to move them. Store new state as a component of the
global system (`metabase.global-system.system`) instead. Then tests can bind it per thread, and a component started
through the system is stopped at shutdown.

- Keep the handle private, and give other namespaces functions over it, so callers don't depend on how the value is
  held. For example, `metabase.change-log.numbering` exposes only `stay-awake!`.
- For plain state, give the handle its initial value, as in
  `(system/mutable-component-handle ::my-thing (constantly {}))`. Deref it to read, and write with `mc/swap!` and
  `mc/reset!` from `metabase.global-system.mutable-component`.
- For a running resource, like an executor, pool or client, make the handle with `(constantly nil)` and start it
  lazily with `(system/ensure-started! handle start-fn stop-fn)`, or with `system/start!` to learn whether this call
  started it. `halt!` then stops it at shutdown. Don't install a resource with `mc/reset!`, since the halt only stops
  what the lifecycle started. If it uses another component, add the edge to `system-dependencies` in
  `metabase.core.core`.
- In tests, override a component with `(mc/with-bindings {handle value} ...)`, or with `mc/with-bindings*` when you
  already have a function. Threads that inherit the binding, like a `future`, share the value and its writes. This is
  safe in `^:parallel` tests. Use `metabase.global-system.test-util/with-root` only when other threads, like Quartz
  workers or the threads serving `mt/client`, must see the value; it fails a `^:parallel` test.
- See `metabase.change-log.numbering` (a lazily started resource), `metabase.premium-features.token-check` (explicit
  start and stop) and `metabase.search.appdb.index` (plain state) for examples.

Immutable values, including a `delay` that computes one once, and per-call local atoms are fine.

## Moving or Renaming Quartz Jobs

Keep a job's `:saved-class` the same when you move its namespace or rename its type. Quartz stores that
class name in the app DB, and `task/defjob` gives the class exactly that name, so a move changes nothing
that is stored.
A new job needs one too: compile without it, and the error prints the entry to paste.

Changing a `:saved-class` deletes the jobs stored under the old name, and their triggers, at the next startup.
The tests in `metabase.app-db.quartz-test` fail with instructions when a job's class name changes, or a job
is added.

## Subpath Deployments

Metabase can be served under a path, such as `site-url` `https://example.com/metabase`, behind a proxy that
strips the path before Metabase sees the request. Request URIs then carry no `/metabase`, so a URL built from
them, or from a hardcoded root-relative path, leaves the subpath.

- Put `(system/site-path)` in front of a root-relative `Location` header or link. Use `(system/site-url)` for
  absolute links, such as those in emails and Slack messages.
- Don't `URI.resolve` a path that starts with `/` against `site-url`: the result drops the site URL's path.
- Test a new redirect or link with a path in `site-url`, through
  `(mt/with-temporary-setting-values [site-url "http://localhost:3000/metabase"] ...)`.

For the frontend rules, see [frontend/AGENTS.md](frontend/AGENTS.md). The `e2e-subpath-smoke` CI job runs the
app behind such a proxy (`e2e/subpath/`) and fails when a request, navigation or link leaves the subpath.

## Ratchets

After changing Clojure suppressions or module-boundary escape hatches, run `./bin/mage kondo-ratchets`.
Fix the underlying issue when possible; suppressions are a last resort and need a nearby explanation.

Inline-ignore budgets live in `.clj-kondo/ratchets.edn` for production code and `.clj-kondo/ratchets-test.edn`
for anything under a `test` directory. Module-boundary escape hatches live in
`.clj-kondo/config/modules/ratchets.edn`.

Explain budget increases in the PR. Do not record reductions in feature PRs: post-merge automation opens
a `Tighten ratchets` PR for them. Use `./bin/mage kondo-ratchets-shrink --seed :linter` only when adding an
inline-ignore budget. If any ratchet file conflicts, run `./bin/merge-kondo-ratchets`.

`metabase.core.module-cycles-test` checks that each cyclic cluster of the module require graph has exactly one
name in `.clj-kondo/config/modules/cycle-clusters.edn`. When it fails, its message says what to change.

`./bin/mage kondo-ratchets` needs the Clojure CLI as well as Babashka. Each ratchet task's `--help` lists its
options, and `./bin/mage kondo-ratchets-history` reports which commits shrank and grew the budgets.

## Tool Preferences

If `clojure-mcp` tools are available, prefer them over shell-based alternatives for Clojure development.
