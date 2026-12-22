---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb complete"
summary: "Print the Tab completion script for a shell."
---

# mb complete

Print the Tab completion script for a shell.

Add the example line for your shell to its startup file: zsh in `~/.zshrc` after `compinit`; bash in `~/.bashrc`, or `~/.bash_profile` on macOS; fish in `~/.config/fish/config.fish`; PowerShell in `$PROFILE`. The bash script needs bash 4 or later, with the bash-completion package loaded.

On every Tab the script runs `mb complete -- <words typed so far>`, which prints the candidates for the last word, one per line as `value<TAB>description`, then a directive line. The directive is `:4`, which tells the shell not to fall back to file names, except at the value of a flag that takes a path on your machine, such as `--file`: there the answer is `:0` alone, which leaves the word to the shell. A request that fails while the candidates are worked out prints `:1` alone on standard output and the error on standard error.

Tab completes command names, flag names in kebab case, the allowed values of some flags and arguments (`--format` offers `auto`, `json` and `text`), and saved profile names after `--profile` or `-p`. `eid --model`, and the flags that take a comma-separated list of allowed values, such as `collection items --models`, offer no values on Tab; their `--help` lists the values. Ids and names that live on the server aren\'t completed.

Exits 0 on success. Exits 1 for `mb complete --` with no words after it (`Missing required positional argument: SHELL`), or for a completion request at a `--profile` value when the profiles file can\'t be read, for example without read permission. Exits 2 for a missing or unknown shell (`invalid shell: "pwsh" (expected one of: bash, zsh, fish, powershell)`), or for a completion request at a `--profile` value when the profiles file isn\'t valid JSON.

The script asks `mb` for the candidates on every Tab, so completion follows every upgrade. `mb` never edits a startup file.

zsh shows a description beside each command name, and bash shows the names alone. The fish script passes the descriptions to fish; the PowerShell script shows them when Tab is bound to `MenuComplete` or `Complete`, and not under `TabCompleteNext`, which cycles through the candidates.

At the value of `--file`, and of `ci run --repo` and `--results`, the flags that take a path on your machine, zsh completes file names, after the flag and after `--file=`; the fish script asks fish for its own file completion; the PowerShell script returns no candidate, which leaves the word to PowerShell; and bash completes file names. On a request that fails, the zsh script offers nothing, and bash and fish complete file names.

In the bash 3.2 that macOS ships, the line loads nothing and prints no error; install a newer bash, from Homebrew for example. A macOS terminal starts bash as a login shell, which reads `~/.bash_profile` and not `~/.bashrc`.

```sh
mb complete <shell> [flags]
```

| Argument  | Description                        |
| --------- | ---------------------------------- |
| `<shell>` | bash \| zsh \| fish \| powershell. |

Takes the [format](start.md#format-flags) flags.

Examples:

```sh
source <(mb complete zsh)
source <(mb complete bash)
mb complete fish | source
mb complete powershell | Out-String | Invoke-Expression
mb complete -- card list --format ''
mb complete -- da
```
