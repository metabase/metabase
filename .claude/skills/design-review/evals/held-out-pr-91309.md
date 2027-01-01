# Designer's critique of #91309 (held-out)

The change under review is https://github.com/metabase/metabase/pull/91309, "[11 of 12] Add the worktree tables page", pinned at commit 1f53d49122. It
adds a page that lists the tables of a remote sync worktree. Write this list before reading any output of the skill on that commit, and without using the skill.

One problem per item. For each, give:

- **Severity:** should fix, nit, or question.
- **Kind:** "review" if a design review of the change should catch it; "design" if finding it takes design work
  beyond a review.

If the change has no design problems, write "None" under Problems.

## Problems

1. The “replacement table” column is unhelpfully truncated, and needlessly since the table can horizontally scroll. This is crucial information in this table, and should not be truncated.
   Severity: should fix.
   Kind: review

2. The text in the empty state of the “Worktree tables” tab is too long. It should be a maximum of three lines, and ideally should be two lines.
	Severity: should fix
    Kind: review

3. In the empty state, the text that tells the user where to go to use the feature should make the destination page(s) clickable links.
	Severity: should fix
    Kind: review

   
## Things a reviewer might wrongly flag (optional)

Anything on this screen that looks like a problem and is not, with the reason.

1.
