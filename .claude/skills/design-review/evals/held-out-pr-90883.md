# Designer's critique of #90883 (held-out)

The change under review is https://github.com/metabase/metabase/pull/90883, "Allow disabling scheduled metadata sync per database", pinned at commit 0d51559b7f. It
adds a per-database switch that turns scheduled metadata sync off. Write this list before reading any output of the skill on that commit, and without using the skill.

One problem per item. For each, give:

- **Severity:** should fix, nit, or question.
- **Kind:** "review" if a design review of the change should catch it; "design" if finding it takes design work
  beyond a review.

If the change has no design problems, write "None" under Problems.

## Problems

1. “Database syncing” and “Scanning for Filter Values” should be indented or somehow otherwise grouped under/within “Choose when syncs and scans happen” since they “belong” to that parent setting.
   Severity: should fix
   Kind: review

2. "Scanning for Filter Values” should be sentence case.
	Severity: nit
    Kind: outside the scope of these changes

## Things a reviewer might wrongly flag (optional)

Anything on this screen that looks like a problem and is not, with the reason.

1.
