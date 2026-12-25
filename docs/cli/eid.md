---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb eid"
summary: "Translate Metabase entity ids (string EIDs) to numeric ids."
---

# mb eid

Translate Metabase entity ids (string EIDs) to numeric ids.

Entity ids are NanoIDs that can start with `-`; pass those via `--body` so the positional parser doesn\'t read them as a flag.

An entity id that starts with `-` can also go last, after `--` (`mb eid --model card -- -s3mHTaWs8T-VLPYEeraG`).

Shell quoting doesn\'t help, because the leading `-` survives into argv. In a body, the IDs are JSON strings: `mb eid --body '{"entity_ids":{"card":["-s3mHTaWs8T-VLPYEeraG"]}}'`.

```sh
mb eid [eids] [flags]
```

| Argument or flag  | Description                                                                                                                                                                                                                                                                                                     |
| ----------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `[eids]`          | Comma-separated EIDs to translate (used with \--model).                                                                                                                                                                                                                                                         |
| `--model <value>` | Entity model for the positional EIDs: action \| card \| collection \| dashboard \| dashboard-card \| dashboard-tab \| dataset \| dimension \| document \| exploration \| measure \| metric \| permissions-group \| pulse \| pulse-card \| pulse-channel \| segment \| snippet \| timeline \| transform \| user. |

Takes the [output](start.md#output-flags), [body](start.md#body-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get core`: entity-id translation and body input

Examples:

```sh
mb eid --model card Ss3mHTaWs8T-VLPYEeraG,5oQpn8LO4qXBRZ1Wq3jIp
mb eid --file translate.json
mb eid --body '{"entity_ids":{"card":["Ss3mHTaWs8T-VLPYEeraG"]}}'
```
