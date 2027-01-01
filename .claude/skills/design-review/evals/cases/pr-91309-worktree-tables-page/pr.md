# [11 of 12] Add the worktree tables page

Part of https://linear.app/metabase/issue/DAT-306

Stacked on https://github.com/metabase/metabase/pull/91307. The PRs of the stack let transforms run in remote sync worktrees and are meant to be merged together, so not every one is useful alone.

<!-- stack -->
### Stack

1. [Give each branch at most one remote sync worktree](https://github.com/metabase/metabase/pull/91416)
2. [Add the remote_sync_table_remapping table and model](https://github.com/metabase/metabase/pull/91295)
3. [Add a switch for transforms in worktrees to the database page](https://github.com/metabase/metabase/pull/91296)
4. [Record the replacement of a target table on the first run](https://github.com/metabase/metabase/pull/91299)
5. [Move the table SQL rewriter to a shared module](https://github.com/metabase/metabase/pull/91300)
6. [Make queries read replacement tables](https://github.com/metabase/metabase/pull/91302)
7. [Cancel and time out transform runs in every worktree](https://github.com/metabase/metabase/pull/91304)
8. [Let transforms connect to databases in every worktree](https://github.com/metabase/metabase/pull/91305)
9. [Order transforms by the names of their targets](https://github.com/metabase/metabase/pull/91306)
10. [Run transforms in worktrees](https://github.com/metabase/metabase/pull/91307)
11. **[Add the worktree tables page](https://github.com/metabase/metabase/pull/91309)** (this PR)
12. [Delete the replacement tables of a deleted worktree](https://github.com/metabase/metabase/pull/91315)
<!-- /stack -->

### Description

Adds the page **Worktree tables** under Data transformation in Data Studio, at `/data-studio/transforms/worktree-tables`, and the endpoint that it reads. The page is part of the remote sync plugin.

- **The endpoint:** `GET /api/ee/remote-sync/table-remapping` lists the table remappings of the worktree that the request works in, each with its database (only the id and the name) and the user who created it. It needs an admin and the `remote-sync` feature. In the main app the list is empty.
- **The page** lists them: database, original table, replacement table, and who created it and when. The list can be searched and sorted.
- **Who sees it:** admins of an instance where remote sync is set up. For everyone else the tab is hidden and the page is not found.
- **Nothing is added or deleted by hand.** The first run of a transform in a worktree creates its remapping, and deleting the worktree deletes it. In the main app, and in a worktree without remappings, the page says how they are created.
- The list loads again after a run of one transform, a pull and a switch to another worktree. After a run with dependencies, an open page keeps its list; the page shows the new list when it is opened again a minute or more after it was left, or after a reload.

This PR replaces the two PRs that added the endpoint and the page separately.

**Docs:** `docs/data-modeling/semantic-layer/worktrees.md` doesn't mention this page yet.

### Demo

The page with one replacement table:

![The page with one replacement table](https://public.linear.app/a24a1a82-ddc8-4567-aacc-c3804ea2385e/4934d9c2-f11c-4c73-8983-62341ab97142/b88b33e5-5561-4cd5-88a0-54852f3051f6)

The page without replacement tables:

![The page without replacement tables](https://public.linear.app/a24a1a82-ddc8-4567-aacc-c3804ea2385e/e2008824-f320-46a3-a7df-2165df411cc8/c279e248-180b-4869-9aa4-1c6bae421b2f)

### How to verify

1. Open a worktree, and run a transform whose database has **Run transforms in worktrees** on.
2. Open Data Studio > Data transformation > Worktree tables. The page lists the target table and its replacement.
3. Sign in as a user who is not an admin. The tab is gone.

### Checklist

- [x] Tests have been added/updated to cover changes in this PR

🤖 Generated with [Claude Code](https://claude.com/claude-code)

Code review: https://shares.metabase.fyi/review-91309-9361e1/

