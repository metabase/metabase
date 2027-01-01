# Restyle admin databases list as a grid of engine cards

### Description

Restyles **Admin → Databases** (`/admin/databases`) from a table into a grid of cards.

- Each database is a card in the style of `/browse/databases`, with the database **engine's logo** in place of the generic database icon (falls back to the database icon when an engine has no logo, and for stub databases).
- Under the name, each card shows the engine name and the date the database was added, matching the header on `/admin/databases/:id`.
- The grid is at most 2 cards across, inside an 800px content column on the secondary page background — the same layout as `/admin/settings/general` (`AdminSettingsLayout`).
- "Databases" uses the 32px (`h1`) heading style.
- Stub databases show a "Stubbed" badge; databases still syncing show a spinner in the card's corner; databases being deleted are faded and not clickable.

Supporting changes:

- `BrowseCard` and `BrowseGrid` move from `metabase/browse/components` to `metabase/common/components/` so the admin feature can use them (feature modules can't import each other). All browse call sites are updated.
- `BrowseCard` accepts a React element as its `icon` and an optional `description` rendered under the title. Its corner radius is now 8px (`sm`), matching the "Add a database" card on `/browse/databases`; this applies to every browse card (databases, schemas, tables).
- The engine-name + "Added …" line is extracted into `DatabaseEngineAndAddedDate`, shared by the database detail header and the cards.

### How to verify

1. Go to Admin → Databases.
2. Cards show engine logos, names, engine name, and added date, 2 across.
3. Click a card → opens `/admin/databases/:id`.
4. Visit `/browse/databases`: cards look the same as before except for the slightly larger corner radius.

### Demo

![Admin databases card grid](https://gist.githubusercontent.com/mazameli/dfbf6adb02b081813bec4d1772e32b91/raw/admin-databases.png)

### Checklist

- [ ] Tests have been added/updated to cover changes in this PR

