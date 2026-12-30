---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb ci"
summary: "Check a branch, or the whole instance, the way CI does."
---

# mb ci

Check a branch, or the whole instance, the way CI does.

## mb ci run

Lint the Metabase instance and test the entities a branch changed, or every test on it with \--all, reporting each check as it finishes.

With \--base, compares \--head with its merge base with \--base and lists in `job.start.checked` the transforms, cards, segments, measures and actions whose files or tests changed, or whose tests at \--head read a test fixture whose file changed. An entity that a changed test, or a test reading a changed fixture, covers but that isn\'t in the repo at \--head is left out of `checked`, and a `missing-<type>` warning names it. Every job runs `lint`; a job whose `checked` is not empty then runs `unit`, even when `lint` fails, so one job reports both stages\' findings. Both stages use the Metabase instance that \--url, MB_URL or \--profile names, tried in that order, which must already hold the branch\'s content. `job.start.mode` is `branch`.

With \--all, `job.start.mode` is `all`, with no `snapshot` or `checked`, and git runs only to find where the run log goes. Every such job runs `lint`, then `unit`, which lists one type\'s tests and runs them before it lists the next, in type order (transform, card, segment, measure, action), then by the id of the entity it tests and then by its own id, and labelled `<entity>: <test>`, with the same `kind`, `detail`, verdicts and error codes as for a branch. Each entity with a test is read for its name; when that read fails for a reason that does not end the stage, its tests still run, labelled `<type> <id>: <test>`, and the first of them carries one `entity-name-unavailable` warning with the failure\'s code and message. The lists hold only the tests the credential can read: Metabase leaves out the tests of an entity it can\'t read, and of an archived one. A type the server can\'t test is left out, and an instance with no test passes `unit` with no check. One of \--all or \--base is required, and \--all can\'t be combined with \--base or \--head.

`lint` reads the instance\'s lint report, which covers every card, transform and segment on the instance that is not archived or managed by Metabase, whatever the change touched; an entity that is already broken fails every job. Each entity with a finding gets one `broken-refs` check: `failed` when a finding is an error, with `detail` `{entity, errors}`, and with its warning findings as the check\'s `warnings`. An instance with no finding gets one passed check, `id` `instance`, whose `detail` is the report\'s summary and whose `ms` is how long the report took. The server answers after it runs the analysis it still owes, which can take many minutes; `lint` waits up to 30 minutes and writes no event meanwhile; with \--format text, a line on stderr shows how long it has waited when stderr is a terminal. A server without the report skips `lint`, which passes, with the reason in `stage.end.skipped`. `lint` ends early, `errored`, with the reason in `stage.end.stopped`, when no credential is configured or `--api-key -` finds none on stdin (`ci.no-credential`), when the credential is not an admin\'s (`ci.lint-forbidden`), and when the report request fails: Metabase rejects the credential (`ci.unauthorized`), the request times out (`ci.timeout`), gets an HTTP error (`ci.http-error`) or cannot connect (`ci.network-error`), or the answer cannot be read (`ci.unreadable-answer`).

For a branch, `unit` runs the instance\'s tests of each checked entity, one check per test whose `kind` names its type. The branch tests an entity when a test file at \--head, such as a TransformTest, names it in its `<type>_id` and has a non-empty `expectations` list. A checked entity the instance does not hold is `refused` with `detail.error_code` `ci.entity-not-on-instance`, and so is one the branch tests but the instance lists no test for (`ci.no-tests-on-instance`), or of a type the instance cannot test (`ci.test-type-unsupported`), or that the instance holds archived (`ci.entity-archived`), or whose tests the CI identity may not list (`ci.test-list-forbidden`); one that neither the branch nor the instance tests gets no check, and fails nothing, and neither does an entity the branch does not test, of a type the instance cannot test, that the instance lacks, whose entity id is invalid, or whose read fails short of a stop. A test that reads a fixture the instance lacks, as when the branch deletes it, is `refused` with `detail.error_code` `<type>-test.missing-fixture`: restore the fixture or drop the input in that branch.

In either mode, an action\'s test runs the action\'s SQL on fixtures, in a transaction that is rolled back; where the database\'s main connection can write, a function, sequence or `COMMIT` in that SQL can still change real data.

Content files are the `.yaml` files Metabase\'s import reads: not dotfiles, under a top-level serialization folder such as `transforms/` or `collections/`. Only committed content is read: when \--head is the checked-out commit, a content file with uncommitted changes is listed in an `uncommitted-content` warning, and its committed version is read.

With \--format json, the default when stdout is not a terminal, writes one JSON event per line (`job.start`, then each stage and check, then `job.end`); `job.start.v` is 4, the version of the events\' shape; a `no-content-changes` warning says when the change touches no content file, so no test ran; an `unread-content` warning lists the content files at \--head that the change did not touch and that could not be read; a test in them does not count as the branch testing its entity, and a change to a fixture that such a test reads does not check its entity; each test\'s result is passed through as the check\'s `detail`, with every row the server sent. With \--format text, the default on a terminal, writes the same events as lines for a person: each failed expectation with up to \--max-rows lines of its missing and extra rows, keyed by the first column, then a count of the rest. The \--results file is JSON whatever the format, and holds every row the server sent. Unless \--no-run-log is set, every run also appends each event, as one JSON line, to `.scratch/ci-runs/<started-at>-<job>.jsonl` under the repository root as it happens, whatever the format and whether or not \--results is set, so a UI can show every run; with \--all, the repository is the work tree that `git rev-parse --show-toplevel` finds for \--repo, and a run keeps no log when git isn\'t installed, can\'t be run, or finds no work tree there that it accepts, such as outside any work tree or in one another user owns that git refuses; the folder holds a `.gitignore` that ignores it, written when it is missing, and a run that crashes or is interrupted keeps its log, which stops before `job.end`. A usage or config error found before `job.start`, such as a \--base git cannot resolve, leaves no log.

Exits 0 when the job passes. Exits 1 after `job.end` when it does not: `state` is `failed` when a check failed (fix what it names), and `errored` when no check failed but one could not judge the change (fix the test or the setup); a failure outranks errors, since it is a finding about the change. Exits 2 on a usage or config error: a bad flag; \--all with \--base or \--head; neither \--all nor \--base; with \--base, a git that isn\'t installed or can\'t be run (`environment.missing-tool`); a \--repo, \--base or \--head that git cannot resolve or relate; with \--all and a run log, a \--repo that is not a folder or can\'t be read; with a run log, a work tree where the log can\'t be written, such as a read-only checkout or one with a file at `.scratch` (`environment.unwritable`), or a log that git would not ignore, such as under a `.gitignore` edited to ignore nothing, in the work tree or in another repository that a `.scratch` link leads into (`environment.not-ignored`), either of which \--no-run-log skips, as the error\'s `remedies` says; a git command that fails in another way, such as `git check-ignore` on the log\'s path (`environment.tool-failed`); or, found after `job.start` when a stage connects, a configuration it cannot use, such as a browser-login profile bound to another URL. A missing credential is not one, since it ends each stage instead.

A test run that times out, loses its connection or gets an HTTP error is an `error` check whose `detail.error_code` starts with `ci.`, and the next test runs. A failure every later request would repeat ends the unit stage early, `errored` unless a check failed, with the reason in `stage.end.stopped`: no Metabase credential is configured or `--api-key -` finds none on stdin (`ci.no-credential`, before any request), Metabase rejects the credential, the server lacks a feature a request needs (data testing, for a transform\'s tests, or one such as `measures` that reading an entity needs), the entity-id lookup fails, under \--all a list of tests fails (`ci.test-list-forbidden` when the credential has no Data Studio access), or Metabase cannot be reached before a test runs. Exits 1 on a crash, such as a content file the change touched that does not parse at \--head, and 130 on an interrupt: the stream stops before `job.end`, the error is on stderr, and no \--results file is left, not even an earlier run\'s. When the reader closes stdout early, the job still runs to the end, writes \--results and exits by its state.

A 403 on the run of a test is a `refused` check, not an `error` check, and so, for a branch, is a 403 on the read of a transform; under \--all that read only names the checks, so a 403 there gives the `entity-name-unavailable` warning. An error the server gives a `transform-test.` code is judged by that code. The unit stage ends early when Metabase can\'t be reached to read a transform or list its tests. A content file that doesn\'t parse at \--head is found before `job.start`, so that crash leaves no log.

```sh
mb ci run [flags]
```

| Flag                      | Description                                                                                       |
| ------------------------- | ------------------------------------------------------------------------------------------------- |
| `--all`                   | Check the whole instance: lint, then every test on it.                                            |
| `--base <value>`          | Ref the branch is compared against.                                                               |
| `--head <value>`          | Ref to check (default: HEAD).                                                                     |
| `--repo <value>`          | Path inside the git work tree to check; with \--all, only where the run log goes. Default: `.`.   |
| `--results <value>`       | Also write every event to this file, as one JSON array, with every row the server sent.           |
| `--run-log, --no-run-log` | Append every event to a log under `.scratch/ci-runs`, so a UI can show the run. Default: `true`.  |
| `--max-rows <value>`      | Row lines each failed expectation shows under `--format text`; 0 shows only counts. Default: `5`. |

Takes the [format](start.md#format-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Needs `lintReport` (v66+, token dependencies) and `transformTests` (v65+, token transforms-testing).

Examples:

```sh
mb ci run --base origin/main
mb ci run --base origin/main --format text --results results.json
mb ci run --all
```
