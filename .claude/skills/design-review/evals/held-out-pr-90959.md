# Designer's critique of #90959 (held-out)

The change under review is https://github.com/metabase/metabase/pull/90959, "Admins can open a client's detail sidebar", pinned at commit fcb91cc7a6. It
adds a detail sidebar for an OAuth client in the admin settings. Write this list before reading any output of the skill on that commit, and without using the skill.

One problem per item. For each, give:

- **Severity:** should fix, nit, or question.
- **Kind:** "review" if a design review of the change should catch it; "design" if finding it takes design work
  beyond a review.

If the change has no design problems, write "None" under Problems.

## Problems

1. "Revoked clients are kept on record.” text below the tabs is placed in an awkward position. If we need to explain a page, we either do it in the empty state, or in a dismissible Alert component. Not as bare permanent text floating on the page.
   Severity: Should fix.
   Kind: Review.

2. The empty state of /monitor/oauth-clients doesn’t explain what this page is for, how entries will show up, or how to configure auth clients.
	Severity: should fix
    Kind: review

3. The helper text below the User filter, "Shows the clients this user can still connect with: they hold an access token or a refresh token that is neither revoked nor expired.”, uses a text style with much too loose line spacing. It should be using the native Description property of the Select component.
	Severity: should fix
    Kind: review

4. The Client column has two lines of text, but the table rows are not tall enough to comfortably fit this. Either split this column into two columns, or increase the row height so that the space above and below the text is at least 16px.
	Severity: should fix
    Kind: review

5. Important columns’ information is needlessly truncated. The table already horizontally scrolls, so the "Requested scope" and “Redirect URIs” columns, as well as the date columns, should be permitted to show their full contents. If that’s not desirable for a list-type column like “Requested scope”, the alternative is to change it to a count of the items in the list, like “Requested scopes: 5”, since there is a detail panel view that can list the individual items in a better form factor.
	Severity: should fix
    Kind: review

6. The “never used” text in the “Last used” column is a different text size than the text in the other table cells, and even in its own column.
	Severity: should fix
    Kind: Review

7. The Users and Activity lists are inappropriately using the attributes table component. For a list of items where each is of the same type, we should be using the list component that’s present in the detail pane of /monitor/dependency-diagnostics/broken for listing the “Broken dependents”.
	Severity: should fix
    Kind: review

## Things a reviewer might wrongly flag (optional)

Anything on this screen that looks like a problem and is not, with the reason.

1.
