---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "Handle errors in a script"
summary: "What a command's exit code means, how a failure prints as JSON, and which error codes to branch on."
---

# Handle errors in a script

A command that fails exits with a code other than `0` and writes its error to stderr.

## Check the exit code

| Code  | Meaning                                                                                                                                                                                   |
| ----- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `0`   | The command succeeded.                                                                                                                                                                    |
| `1`   | The command ran and failed: Metabase couldn't be reached or refused the request, a JSON body other than an MBQL 5 query failed validation, or a run or test failed.                       |
| `2`   | The CLI refused the command, such as for an invalid flag, an invalid MBQL 5 query, no login, or a server without a feature it needs. Also a problem on your machine, such as git missing. |
| `130` | Ctrl+C interrupted the command or cancelled a prompt.                                                                                                                                     |

[`mb auth login`](../auth.md#mb-auth-login) exits `2` when its credential check fails for any reason.

## Read the error as JSON

When [the output is JSON](output.md), the error is too:

```json
{
  "ok": false,
  "error": {
    "category": "http",
    "code": "http.not-found",
    "message": "Not found: GET /api/card/1.",
    "remedies": [],
    "exitCode": 1
  }
}
```

Branch on `code`, which is stable, and not on `message`, whose wording can change. `remedies` holds the next steps that the CLI suggests, which `message` also ends with. The name suggested for a mistyped command or flag is only in `message`.

Some mistakes in the command line itself print as text unless you pass `--json`, and an invalid `--format`, or `--json` with `--format text`, always does. Stderr can also hold warnings, so pick out the error's line before you parse it:

```sh
if ! mb card get <card-id> --json > card.json 2> error.log; then
  code=$(grep '^{"ok":false' error.log | jq -r '.error.code')
  echo "mb failed: $code" >&2
fi
```

To add the request and other `detail` to an error, set `MB_VERBOSE=1`. Its fields differ between errors, so don't branch on them.

## Branch on the error code

The same error code can come with different exit codes, so read `exitCode` too.

| Error code                             | Meaning                                                                                                                                                                        |
| -------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `usage.unknown-command`                | No command has that name.                                                                                                                                                      |
| `usage.unknown-flag`                   | The command doesn't have the flag.                                                                                                                                             |
| `usage.missing-argument`               | A required argument or flag is missing, or a prompt was needed with no terminal to ask on.                                                                                     |
| `usage.invalid-value`                  | The CLI refused a value or an MBQL 5 query, whose list of errors is on stdout, or hit a configuration error that no other code covers, such as a browser login that timed out. |
| `usage.conflicting-flags`              | Flags that can't be combined, or a flag given more than once.                                                                                                                  |
| `auth.not-logged-in`                   | The profile has no credential, or its login can't be refreshed.                                                                                                                |
| `auth.rejected`                        | Metabase rejected the credential (HTTP 401).                                                                                                                                   |
| `auth.forbidden`                       | The user doesn't have permission.                                                                                                                                              |
| `auth.profile-refreshed`               | The server changed since the profile last checked it, and the profile is up to date again. Retry once.                                                                         |
| `auth.profile-refreshed-maybe-applied` | The same, but the command sent a write that may have landed. Check before you retry.                                                                                           |
| `server.feature-missing`               | The server lacks a feature or license that the command needs, or is too new for it.                                                                                            |
| `server.version-too-old`               | The command needs a newer Metabase.                                                                                                                                            |
| `server.route-missing`                 | The server doesn't have the endpoint, even where its version should, as on a pre-release build.                                                                                |
| `server.no-matching-sdk`               | No published Embedding SDK matches the server's version.                                                                                                                       |
| `http.not-found`                       | The item doesn't exist (HTTP 404).                                                                                                                                             |
| `http.conflict`                        | The request conflicts with existing state (HTTP 409).                                                                                                                          |
| `http.rate-limited`                    | The server is rate limiting requests (HTTP 429).                                                                                                                               |
| `http.redirect`                        | The server answered with a redirect, usually from a wrong URL or scheme.                                                                                                       |
| `http.client-error`                    | Any other 4xx answer, or an answer of the wrong content type, often from a proxy in front of Metabase.                                                                         |
| `http.server-error`                    | A 5xx answer.                                                                                                                                                                  |
| `network.unreachable`                  | The server couldn't be reached, or the connection dropped.                                                                                                                     |
| `network.tls`                          | The TLS connection failed, such as on a certificate that the OS doesn't trust.                                                                                                 |
| `timeout`                              | A request or a wait timed out.                                                                                                                                                 |
| `environment.missing-tool`             | A program that the command runs, such as git, isn't on `PATH`.                                                                                                                 |
| `environment.tool-failed`              | A program that the command runs, such as git, failed.                                                                                                                          |
| `environment.unwritable`               | `mb ci run` can't write its run log. Pass `--no-run-log` to run without it.                                                                                                    |
| `environment.not-ignored`              | git doesn't ignore a file that the command writes and that holds data from the server.                                                                                         |
| `interrupted`                          | Ctrl+C interrupted the run, or a prompt was cancelled.                                                                                                                         |
| `input.invalid`                        | A JSON body or document failed validation. An invalid MBQL 5 query gives `usage.invalid-value` instead.                                                                        |
| `response.unexpected-shape`            | The server answered with a shape that the CLI doesn't expect.                                                                                                                  |
| `write.partial`                        | The server applied only part of a write.                                                                                                                                       |
| `result.failed`                        | The operation ran and reported a failure, such as a failing test.                                                                                                              |
| `internal`                             | An unexpected failure, such as a file that the CLI can't read or write, or a CLI bug.                                                                                          |
