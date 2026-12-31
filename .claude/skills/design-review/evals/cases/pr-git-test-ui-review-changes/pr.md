# Remote sync: review changes before pushing

The push dialog now shows what a push would change, by whom and when:

- Each changed item gets a short summary of what changed, for example
  "Removed question ... from the dashboard", "Edited the SQL (+1 -0 lines)"
  or "Changed the filter Total > 100 to Total > 150".
- Who changed each item and when, from the revision history since the
  last sync. The list can be grouped by item or by person.
- A YAML diff of each item, side by side or inline.
- A Revert button per item that restores its last-synced state. It refuses,
  with a message naming what to revert first, when other changes depend on
  the item.
- The commit is authored by the person who pushes, lists who changed what
  with the summaries, and credits the other editors with Co-authored-by
  trailers.

New endpoint: POST /api/ee/remote-sync/dirty/revert. GET /dirty items gain a
summary.

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>

