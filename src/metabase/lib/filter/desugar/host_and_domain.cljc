(ns metabase.lib.filter.desugar.host-and-domain
  "The rewrite of the `:host`, `:domain`, `:subdomain` and `:path` clauses to `:regex-match-first`.

  Each regular expression here is text, and not a regular expression of the platform: the database runs it. As text
  it is the same on the JVM and in ClojureScript, where a regular expression prints differently: `(str #\"a/b\")` is
  `\"a/b\"` on the JVM and `\"/a\\/b/\"` in ClojureScript."
  (:require
   [metabase.lib.schema.mbql-clause :as lib.schema.mbql-clause]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]))

;;; TODO (Cam 8/18/25) -- we should rewrite these with [[metabase.util.regex]] to make them actually readable

(def host-pattern
  "Extracts the \"host\" from a URL or an email. By host we mean the main domain name and the TLD, eg. `metabase.com`,
  `amazon.co.jp`, `bbc.co.uk`. For a URL, this is not the RFC3986 \"host\", which would include any subdomains and the
  optional `:3000` port number.

  For an email, this is generally the part after the @, but it will skip any subdomains:

    someone@email.mycompany.net -> mycompany.net

  Referencing the indexes below:

  1.  Positive lookbehind: Just past one of:

  2. `@`  from an email or URL userinfo@ prefix

  3. `//` from a URL scheme

  4. `.` from a previous subdomain segment

  5. Start of string

  6. Negative lookahead: don't capture `www` as part of the domain

  7. Main domain segment

  8. Ending in a dot

  9.  Optional short final segment (eg. `co` in `.co.uk`)

  10. Top-level domain

  11. Optional `:port`, `/path`, `?query` or `#hash`

  12. Anchor to the end"
  ;1   2 3  4   5 6         7           8  9                       10          11           12
  "(?<=@|//|\\.|^)(?!www\\.)[^@\\.:/?#]+\\.(?:[^@\\.:/?#]{1,3}\\.)?[^@\\.:/?#]+(?=[:/?#].*$|$)")

(def domain-pattern
  "Deliberately no ^ at the start; there might be several subdomains before this spot. By \"short tail\" below, I mean a
  pseudo-TLD nested under a proper TLD. For example, `mycompany.co.uk`.

  This can accidentally capture a short domain name, eg.

    \"subdomain.aol.com\" -> \"subdomain\"

  , oops. But there's a load of these, not a short list we can include here, so it's either preprocess the (huge)
  master list from Mozilla or accept that this regex is a bit best-effort. Referencing the indexes below:

  1.  Positive lookbehind: Just past one of:

  2. `@` from an email or URL userinfo@ prefix

  3. `//` from a URL scheme

  4. `.` from a previous subdomain segment

  5. Start of string

  6. Negative lookahead: don't capture `www` as the domain

  7. One domain segment

  8. Positive lookahead: Either:

  9. Short final segment (eg. `.co.uk`)

  10. Top-level domain

  11. Optional `:port`, `/path`, `?query` or `#hash`

  12. Anchor to end Or:

  13. Top-level domain

  14. Optional `:port`, `/path`, `?query` or `#hash`

  15. Anchor to end"
  ;1   2 3  4   5 6         7           (8    9                  10          11          12|   13          14           15)
  "(?<=@|//|\\.|^)(?!www\\.)[^@\\.:/?#]+(?=\\.[^@\\.:/?#]{1,3}\\.[^@\\.:/?#]+(?:[:/?#].*)?$|\\.[^@\\.:/?#]+(?:[:/?#].*)?$)")

(def subdomain-pattern
  "This grabs the first segment that isn't `www`, AND excludes the main domain name. See [[domain-regex]] for more
  details about how those are matched.

  Referencing the indexes below:

  1. Positive lookbehind: Just past one of:

  2. `@` from an email or URL `userinfo@` prefix

  3. `//` from a URL scheme

  4. `.` from a previous subdomain segment

  5. Start of string

  6. Negative lookahead: don't capture `www` as the domain

  7. Negative lookahead: don't capture the main domain name or part of the TLD That would look like:

  8. The next segment we *would* capture as the subdomain

  9. Optional short segment, like `co` in `.co.uk`

  10. Top-level domain

  11. Optionally more URL things: `:port` or `/path` or `?query` or `#fragment`

  12. End of string

  13. Match the actual subdomain

  14. Positive lookahead: the . after the subdomain, which we want to detect but not capture."
  ;1   2 3  4   5 6         7  8             9                      10         11           12 13        14
  "(?<=@|//|\\.|^)(?!www\\.)(?![^\\.:/?#]+\\.(?:[^\\.:/?#]{1,3}\\.)?[^\\.:/?#]+(?:[:/?#].*)?$)[^\\.:/?#]+(?=\\.)")

(def path-pattern
  "This regex is just a hack. It's actually really hard to just match the path with a regex.

  This will match:

  - `google.com/`

  - `google.com/abc`

  - `google.com/abc?hjfds`"
  "(?<=\\.[^/]{1,10})/[^#?]*")

(mu/defn desugar-host-and-domain :- ::lib.schema.mbql-clause/clause
  "Rewrite the `:host`, `:domain`, `:subdomain` and `:path` clauses in `expression` to `:regex-match-first` clauses."
  [expression :- ::lib.schema.mbql-clause/clause]
  (match/replace-all expression
    [:host opts expr]
    [:regex-match-first opts expr host-pattern]

    [:domain opts expr]
    [:regex-match-first opts expr domain-pattern]

    [:subdomain opts expr]
    [:regex-match-first opts expr subdomain-pattern]

    [:path opts expr]
    [:regex-match-first opts expr path-pattern]))
