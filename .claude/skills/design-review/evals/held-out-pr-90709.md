# Designer's critique of #90709 (held-out)

The change under review is https://github.com/metabase/metabase/pull/90709, "HTTP actions 14 of 25: HTTP action page: Definition and Dependencies tabs", pinned at commit 4975a70aa8. It
adds the Definition and Dependencies tabs of the HTTP action page in Data Studio. Write this list before reading any output of the skill on that commit, and without using the skill.

One problem per item. For each, give:

- **Severity:** should fix, nit, or question.
- **Kind:** "review" if a design review of the change should catch it; "design" if finding it takes design work
  beyond a review.

If the change has no design problems, write "None" under Problems.

## Problems

1. Overall, /data-studio/actions/:id looks wrong. It’s using a pattern from the side column of pages like the Metric or Published Tables detail pages and treating it as a full-width page. This page either needs a redesign, or should be a side panel.
   Severity: should fix
   Kind: design

2. The Alert variant used here has a background color that’s too similar to the other gray cards on the page without being the exact same.
	Severity: nit
    Kind: review

3. "Without one, the service's.” is a fragment, not a complete sentence.
	Severity: should fix
    Kind: review

4. The “Body” section has a well that only ever says “JSON” with an icon next to it, which serves no purpose.
	Severity: should fix
    Kind: review

## Things a reviewer might wrongly flag (optional)

Anything on this screen that looks like a problem and is not, with the reason.

1. The gray-on-gray cards that the different sections use. This is an established pattern that we have for side margin supporting information on Metric and Published Tables detail pages.
