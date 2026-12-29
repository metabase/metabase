---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb open"
summary: "Open Metabase content in the browser, or print its URL."
---

# mb open

Open Metabase content in the browser, or print its URL.

With no type, opens the instance\'s home page. When stdout is a terminal the URL opens in a browser and is printed; under \--no-browser, or when stdout is not a terminal, it is only printed. The URL is built from \--url, MB_URL or the profile\'s stored URL. A user and password that URL carries are left out of the URL printed, and kept in the one the browser opens. Percent-encode a `/`, `?` or `#` in that password: a URL with an `@` past its host exits 2 and prints and opens nothing. A card\'s path depends on its type and a table\'s link names its database, so a card or a table is read from the server. Every other type needs no credential and no request.

```sh
mb open [type] [id] [flags]
```

| Argument or flag | Description                                                                                                              |
| ---------------- | ------------------------------------------------------------------------------------------------------------------------ |
| `[type]`         | What to open: card, dashboard, collection, document, database, table, transform, transform-job (default: the home page). |
| `[id]`           | The item\'s id, a positive integer, required with a type.                                                                |
| `--browser`      | Open the URL in a browser when stdout is a terminal (the default); \--no-browser only prints it.                         |

Takes the [format](start.md#format-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get core`: handing a link back to the user

Examples:

```sh
mb open
mb open dashboard 12
mb open card 3 --no-browser
URL=$(mb open table 7 --format text)
```
