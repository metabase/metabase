#!/usr/bin/env bash
# Checks the docs links: every link in the markdown under docs/, every `url` in
# docs/util/data/nav.yml, and every metabase.com/docs/latest link written out in the source code
# (the page has to exist under docs/, and so does any #anchor).
#
#   docs/util/check-links.sh                   # all three
#   docs/util/check-links.sh docs              # only the markdown under docs/, incl. the SDK snippets
#   docs/util/check-links.sh nav               # only nav.yml
#   docs/util/check-links.sh src               # only the source code
#   docs/util/check-links.sh site              # metabase.com links, docs images on the CDN too, against the live site
#   docs/util/check-links.sh cdn [ref]         # docs image CDN urls added since ref (origin/master), live
#   docs/util/check-links.sh --external [nav]  # also fetch external links (slow, needs network)
#
# Without --external, links to other sites are skipped, which is how CI runs it
# (.github/workflows/docs-links.yml). Needs lychee (https://lychee.cli.rs) and jq. Set LINKS_REPORT to a
# file to also collect every failure there (.github/workflows/docs-links-site.yml files it as a Linear issue).
set -euo pipefail

cd "$(dirname "$0")/../.."

nav=docs/util/data/nav.yml
site=https://www.metabase.com

for tool in lychee jq; do
  if ! command -v "$tool" >/dev/null; then
    echo "$tool is not installed (brew install $tool)" >&2
    exit 1
  fi
done

external=0
what=all
since=origin/master
for arg in "$@"; do
  case "$arg" in
    --external) external=1 ;;
    docs|nav|src|site|cdn) what=$arg ;;
    *) if [ "$what" = cdn ]; then since=$arg; else echo "usage: $0 [--external] [docs|nav|src|site|cdn [ref]]" >&2; exit 2; fi ;;
  esac
done

cdn_url='https://cdn\.metabase\.com/docs/[^][:space:]"'"'"'`<>()\\|]*'

# Full metabase.com/docs/latest URLs would be skipped offline, and the live /docs/latest is the last release,
# which lacks pages added on master since. So map each one back to its markdown file under docs/. --include
# takes precedence over --offline and the config's excludes, so the API reference drops its #tag/... anchors
# here: Scalar renders them client-side.
docs_latest_args=(--include '^https?://(www\.)?metabase\.com/docs/latest/'
                  --remap "^https?://(www\.)?metabase\.com/docs/latest/api(\.html)?(#.*)?\$ file://$PWD/docs/api.html"
                  --remap "^https?://(www\.)?metabase\.com/docs/latest/([^#?]+?)(\.html)?(\?[^#]*)?(#.*)?\$ file://$PWD/docs/\$2.md\$5")
lychee_args=(--config ./.lychee/config.toml "${docs_latest_args[@]}")
[ "$external" -eq 1 ] || lychee_args+=(--offline)

# Prints each failure in lychee's JSON report ($1) as "path:line: url: status", with a GitHub annotation in
# CI, and appends it to $LINKS_REPORT when that's set. Checks that render their urls into a temporary file
# pass $2, which holds the real path:line for each line of that file. Sets `total` and `count`.
# lychee exits 2 when links fail but still prints the report. It also exits 2 on a bad flag and prints
# nothing, so trust the report, not the exit code.
print_failures() {
  local report=$1 locations=${2:-} file line url text location
  total=$(jq -e -r '.total' <<<"$report") || {
    echo "lychee produced no report (see errors above)" >&2
    return 1
  }
  count=0
  while IFS=$'\t' read -r file line url text; do
    [ -n "$line" ] || continue
    count=$((count + 1))
    if [ -n "$locations" ]; then
      location=$(sed -n "${line}p" "$locations" | cut -d: -f1,2)
    else
      location=$file:$line
    fi
    url=${url#file://$PWD/docs/}
    echo "$location: $url: $text"
    if [ -n "${LINKS_REPORT:-}" ]; then
      echo "$location: $url: $text" >> "$LINKS_REPORT"
    fi
    if [ -n "${GITHUB_ACTIONS:-}" ]; then
      echo "::error file=${location%:*},line=${location##*:}::$url: $text"
    fi
  # lychee reports a url it already checked as "Error (cached)", so reuse the first status for it.
  done < <(jq -r '[.error_map | to_entries[] | .key as $file | .value[]
                   | {$file, line: .span.line, url, text: .status.text}] as $failures
                  | ($failures | map(select(.text | test("cached") | not)) | INDEX(.url)) as $first
                  | $failures[] | "\(.file)\t\(.line)\t\(.url)\t\($first[.url].text // .text)"' <<<"$report")
}

check_docs() {
  echo "Checking links in docs/"
  local report total count
  report=$(lychee docs "${lychee_args[@]}" --no-progress --format json || true)
  print_failures "$report" || return 1
  echo "Checked $total links in docs/, $count broken"
  [ "$count" -eq 0 ]
}

# The TypeDoc snippets in docs/embedding/sdk/api/snippets only reach readers through {% include_file %},
# which lychee doesn't expand, and the config skips docs/embedding/sdk/api. So check their links on their
# own, the same from every page that includes them. Each non-external link has to be
# /docs/latest/embedding/sdk/api/<Type>.md, whose generated <Type>.html (and #anchor) has to exist. Anything
# else fails up front: a relative link resolves against the includer, and lychee would skip other forms.
check_snippets() {
  echo "Checking links in the SDK snippets"
  local tmpdir links locations rendered report total count location url invalid=0
  tmpdir=$(mktemp -d)
  trap 'rm -rf "$tmpdir"' RETURN
  links=$tmpdir/links
  locations=$tmpdir/locations
  # The .md extension matters: lychee only looks for markdown links in markdown files.
  rendered=$tmpdir/snippet-links.md

  git grep -nIoE '\]\([^)]+\)' -- docs/embedding/sdk/api/snippets |
    sed -E 's/\]\((.*)\)$/\1/' | grep -vE '^[^:]+:[0-9]+:https?://' > "$links" || true
  if [ ! -s "$links" ]; then
    echo "No links found in docs/embedding/sdk/api/snippets" >&2
    return 1
  fi

  local api_link='^[^:]+:[0-9]+:/docs/latest/embedding/sdk/api/[A-Za-z0-9_]+\.md(#[a-z0-9-]+)?$'
  while IFS= read -r line; do
    invalid=$((invalid + 1))
    location=$(cut -d: -f1,2 <<<"$line")
    url=$(cut -d: -f3- <<<"$line")
    echo "$location: $url: not a /docs/latest/embedding/sdk/api/<Type>.md link"
    if [ -n "${LINKS_REPORT:-}" ]; then
      echo "$location: $url: not a /docs/latest/embedding/sdk/api/<Type>.md link" >> "$LINKS_REPORT"
    fi
    if [ -n "${GITHUB_ACTIONS:-}" ]; then
      echo "::error file=${location%:*},line=${location##*:}::$url: not a /docs/latest/embedding/sdk/api/<Type>.md link"
    fi
  done < <(grep -vE "$api_link" "$links" || true)
  grep -E "$api_link" "$links" > "$locations" || true
  sed -E "s#^[^:]+:[0-9]+:(.*)\$#- [snippet]($site\1)#" "$locations" > "$rendered"

  report=$(lychee --config ./.lychee/config.toml --offline --include-fragments=full --no-progress \
                  --format json --include '^https?://(www\.)?metabase\.com/docs/latest/' \
                  --remap "^https?://(www\.)?metabase\.com/docs/latest/([^#]+)\.md(#.*)?\$ file://$PWD/docs/\$2.html\$3" \
                  "$rendered" || true)
  print_failures "$report" "$locations" || return 1
  count=$((count + invalid))
  echo "Checked $((total + invalid)) links in the SDK snippets, $count broken"
  [ "$count" -eq 0 ]
}

# lychee can't read YAML, so render the nav as markdown with one line per nav.yml line: a link on
# each `url:` line, blank everywhere else. That way lychee's line numbers are nav.yml line numbers.
# Urls with a scheme (https://...) or a leading slash (/learn/..., which is on the site, not in
# docs/) are only rendered when checking external links.
check_nav() {
  echo "Checking urls in $nav"
  local root tmpdir rendered locations report total count
  root=$PWD/docs
  tmpdir=$(mktemp -d)
  trap 'rm -rf "$tmpdir"' RETURN
  # The .md extension matters: lychee only looks for markdown links in markdown files.
  rendered=$tmpdir/nav-links.md
  locations=$tmpdir/locations

  awk -v external="$external" -v site="$site" '
    match($0, /^[[:space:]]*(- )?url:[[:space:]]*/) {
      url = substr($0, RLENGTH + 1)
      gsub(/^["'"'"']|["'"'"']?[[:space:]]*$/, "", url)
      if (url ~ /^\//) url = site url
      else if (url !~ /^[a-z][a-z0-9+.-]*:/) url = "/" url
      if (external || url !~ /^[a-z][a-z0-9+.-]*:/) { print "- [nav](" url ")"; next }
    }
    { print "" }
  ' "$nav" > "$rendered"
  awk -v nav="$nav" '{ print nav ":" NR }' "$nav" > "$locations"

  report=$(lychee "${lychee_args[@]}" --root-dir "$root" --fallback-extensions md,html \
                  --include-fragments --no-progress --format json "$rendered" || true)
  print_failures "$report" "$locations" || return 1
  echo "Checked $total nav urls, $count broken"
  [ "$count" -eq 0 ]
}

# Full metabase.com/docs URLs in the source code (TSDoc, error messages, emails, docstrings), mapped back to
# docs/ like the ones in docs/. git grep pulls the URLs out first because lychee can't parse every string
# in source code as a URL (postgres://user:pw@host:port).
# Links built with useDocsUrl/getDocsUrl aren't literal URLs, so bin/verify-doc-links checks those. Unit
# specs only repeat what those helpers return, and resources/openapi/openapi.json is generated from src docstrings.
check_src() {
  echo "Checking docs links in the source code"
  local tmpdir locations rendered report total count
  tmpdir=$(mktemp -d)
  trap 'rm -rf "$tmpdir"' RETURN
  locations=$tmpdir/locations
  # The .md extension matters: lychee only looks for markdown links in markdown files.
  rendered=$tmpdir/src-links.md

  # path:line:url, one per line. Urls built with ${...} can't be checked, and trailing punctuation is
  # usually the end of a sentence in a docstring.
  git grep -nIoE 'https?://(www\.)?metabase\.com/docs/latest/[^][:space:]"'"'"'`<>()\\]*' \
    -- frontend/src enterprise/frontend/src src enterprise/backend/src resources modules \
       .github/ISSUE_TEMPLATE README.md ':!*.unit.spec.*' ':!resources/openapi/openapi.json' |
    grep -v '\${' | sed -E 's/[.,;:]+$//' > "$locations" || true
  sed -E 's/^[^:]+:[0-9]+:(.*)$/- [src](\1)/' "$locations" > "$rendered"

  report=$(lychee --config ./.lychee/config.toml --offline --include-fragments=full --no-progress \
                  --format json "${docs_latest_args[@]}" "$rendered" || true)
  print_failures "$report" "$locations" || return 1
  echo "Checked $total docs links in the source code, $count broken"
  [ "$count" -eq 0 ]
}

# The offline checks only see pages under docs/. The rest of metabase.com (/learn, /product, /cloud, and
# redirects the site sets up itself) can only be checked live, so this fetches every metabase.com url in
# the repo and fails on a redirect as well as a 404: a link that works only through a redirect breaks
# silently when the site drops the redirect. Too slow and too dependent on the site for every PR, so CI
# runs it weekly (.github/workflows/docs-links-site.yml).
check_site() {
  echo "Checking metabase.com links against the live site"
  local tmpdir locations total count
  tmpdir=$(mktemp -d)
  trap 'rm -rf "$tmpdir"' RETURN
  locations=$tmpdir/locations

  git grep -nIoE 'https?://((www|cdn)\.)?metabase\.com(/[^][:space:]"'"'"'`<>()\\|]*)?' \
    -- docs frontend/src enterprise/frontend/src src enterprise/backend/src resources modules \
       .github/ISSUE_TEMPLATE README.md ':!*.unit.spec.*' ':!resources/openapi/openapi.json' ':!docs/embedding/sdk/api' ':!docs/api.json' |
    grep -v -e '\${' -e '{{' -e '{%' | sed -E "s/[.,;:']+\$//" > "$locations" || true
  check_live "$locations" || return 1
  echo "Checked $total metabase.com links, $count broken or redirected"
  [ "$count" -eq 0 ]
}

# Docs images on the CDN are only uploaded by .github/workflows/docs-images-cdn.yml, so a PR checks the CDN
# urls it adds right away. The weekly site check covers the rest.
check_cdn() {
  echo "Checking docs image CDN urls added since $since"
  local tmpdir added locations total count
  tmpdir=$(mktemp -d)
  trap 'rm -rf "$tmpdir"' RETURN
  added=$tmpdir/added
  locations=$tmpdir/locations

  git diff "$since" -- docs README.md | grep '^+' | grep -oE "$cdn_url" | sort -u > "$added" || true
  if [ ! -s "$added" ]; then
    echo "No docs image CDN urls added"
    return 0
  fi
  git grep -nIoE "$cdn_url" -- docs README.md | grep -F -f "$added" > "$locations" || true
  check_live "$locations" || return 1
  echo "Checked $total docs image CDN urls, $count broken or redirected"
  [ "$count" -eq 0 ]
}

# Fetches each url in $1 (path:line:url per line) live, failing on a redirect as well as a 404.
check_live() {
  local locations=$1 rendered=$1.md report
  sed -E 's/^[^:]+:[0-9]+:(.*)$/- [live](\1)/' "$locations" > "$rendered"
  report=$(lychee --no-progress --format json --max-redirects 0 --max-concurrency 8 --max-retries 3 \
                  --timeout 30 --accept '200..=204,429' \
                  "${site_not_links[@]/#/--exclude=}" "$rendered" || true)
  print_failures "$report" "$locations"
}

# Urls the live check skips, as regexes for lychee's --exclude: strings that look like metabase.com links
# but aren't followed by anyone, and docs pages the offline checks cover. Fix a real link instead of adding
# it here.
site_not_links=(
  # The live /docs/latest is the last release, so pages added or moved on master since then redirect or 404.
  '^https?://(www\.)?metabase\.com/docs/latest/'
  # Bare metabase.com: CSP origins, the OpenRouter attribution header, a dummy host for parsing paths.
  '^https?://metabase\.com/?$'
  # VersionUpdateNotice appends the version to this.
  '^https://www\.metabase\.com/docs/$'
  # Example data in the regexextract docs.
  'utm_campaign=(alice|neo)$'
)

status=0
case "$what" in
  all)  check_docs || status=1; echo; check_snippets || status=1; echo; check_nav || status=1; echo
        check_src || status=1 ;;
  docs) check_docs || status=1; echo; check_snippets || status=1 ;;
  nav)  check_nav  || status=1 ;;
  src)  check_src  || status=1 ;;
  site) check_site || status=1 ;;
  cdn)  check_cdn  || status=1 ;;
esac
exit "$status"
