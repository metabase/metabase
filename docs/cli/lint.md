---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb lint"
summary: "Check the instance's content against the lint rules."
---

# mb lint

Check the instance\'s content against the lint rules.

Reports one entry of `results` per violation of a lint rule: the rule (`rule_id`, described in `rules`), the entity by its serialization `entity_id` (its type and numeric `id` are in `entities`), a message, and the `cause` when one was traced. Exits 1 when the report\'s `status` is `failed`, also when that report is over \--max-bytes and is not printed; a passed report exits 0, or 2 when it is over \--max-bytes. A refused key, a server error or a timeout also exits 1, with no report. Requires an admin credential. Can take minutes right after a large import; gives up after 30 minutes with a timeout.

```sh
mb lint [flags]
```

Takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Needs `lintReport` (v66+, token dependencies).

Examples:

```sh
mb lint
mb lint --json
mb lint --json --fields status,summary
```
