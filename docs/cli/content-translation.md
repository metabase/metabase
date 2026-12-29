---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb content-translation"
summary: "Download or replace the content translation dictionary."
---

# mb content-translation

Download or replace the content translation dictionary.

Every command on this page takes the [profile](start.md#profile-flags) and [connection](start.md#connection-flags) flags.

Every command on this page needs `contentTranslation` (token content_translation).

The dictionary is outside Remote Sync: `mb git-sync import` and `mb git-sync export` don\'t deploy it.

## mb content-translation download

Stream the complete content translation dictionary as CSV.

Streams the active dictionary to stdout with the server\'s CSV formatting. Redirect stdout to preserve it as a file that can be reviewed, versioned, or uploaded later. A stream runs for as long as the server keeps sending. One that sends nothing for 30000 ms, or breaks off, exits 1 and leaves what arrived on stdout, so check the exit code before you use the output. An empty dictionary downloads as Metabase\'s four-row sample dictionary, not a header-only file. Needs an admin credential.

```sh
mb content-translation download [flags]
```

Examples:

```sh
mb content-translation download > metabase-content-translations.csv
mb content-translation download --profile prod > translations.csv
```

## mb content-translation upload

Replace the complete content translation dictionary from CSV.

Uploads one complete dictionary and replaces every active content translation on the server, so never send only the rows you changed. Don\'t upload the four-row sample that an empty dictionary downloads as. Keep the canonical full CSV in version control and download the current dictionary before replacing it. Metabase accepts dictionaries up to 1.5 MiB. Needs an admin credential.

```sh
mb content-translation upload [flags]
```

| Flag             | Description                                                |
| ---------------- | ---------------------------------------------------------- |
| `--file <value>` | Required. Path to the complete translation dictionary CSV. |

Also takes the [output](start.md#output-flags) flags.

Examples:

```sh
mb content-translation upload --file translations.csv
mb content-translation upload --file translations.csv --profile prod --json
```
