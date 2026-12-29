# `scan_tokens`

An experimental second version of `./bin/mage -token-scan`, written in [Blood](https://blood-lang.org/). It uses the same patterns and the same whitelist (`mage/resources/token_scanner/token_whitelist.txt`).

Nothing runs this tool: no commit hook, no CI job. `./bin/mage -token-scan` is still the check that protects the repo. Blood is pre-alpha.

## Build and run

You need Blood 0.0.23 and Clang 16 or newer.

```sh
cd bin/scan-tokens
blood check && blood test && blood lint
blood build --release scan_tokens.main -o ./scan_tokens

cd ../..
bin/scan-tokens/scan_tokens deps.edn bb.edn   # some files
bin/scan-tokens/scan_tokens -a -v             # all files
```

It exits 0 when clean, 1 when it finds a token, and 2 when it can't finish the scan.

## Same behavior as mage, on purpose

- The hash pattern doesn't match a bare 64-digit hex token. The Clojure regex says `\\b`, which is a literal backslash and `b`.
- `-a` skips top-level files and anything under a dot-name, such as `.github/`.

If you fix one of these in `mage/src/mage/token_scan.clj`, change it here too.

## Benchmark

`./bench.sh` compares the two scanners in about a minute.
