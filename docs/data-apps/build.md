---
title: Data apps
summary: Data apps are custom apps that an AI coding agent builds on your semantic layer. They show your data in any layout you want, and can let people add, edit, and delete rows.
---

# Data apps

![An example data app: a sales overview of a storefront](https://cdn.metabase.com/docs/a48e3eb34be4b7dcb9939c731414a17aa2f0e231ae75b8fafc6c0582974bb808/example-data-app.png)

{% include plans-blockquote.html feature="Data apps" is_plural=true %}

Data apps are custom apps that you build on your Metabase data. Like a dashboard, a data app shows charts and tables from your [semantic layer](../data-modeling/semantic-layer/library.md). But an app isn't limited to cards and filters on a grid: an app can have its own layout, its own pages, and forms that add, edit, or delete rows in your database. You can build apps like portals, review queues, and forms, without having to stand up a separate app and backend.

A data app runs with the permissions of the person who opens it, so people see only the Metabase data that they're allowed to see. See [what a data app can read and write](#what-a-data-app-can-read-and-write).

This page is the reference for data apps. To set up your tools and build your first app step by step, check out [Getting started with data apps](./getting-started.md).

## Requirements for data apps

- A Pro or Enterprise plan.
- An admin account. Only admins can build and manage apps.
- An AI coding agent, like Claude Code or Codex.
- The [Metabase CLI](../installation-and-operation/metabase-cli.md) (`mb`), version 0.5.14 or later. To update the CLI, run `mb upgrade`.
- Node.js on your computer: version 22 (22.22.2 or later), version 24 (24.15 or later), or version 26 or later.
- A Git repository that your Metabases connect to with [Git integration](../data-modeling/semantic-layer/git-integration.md), and permission to push to it. Metabase gets apps from the repository, which also keeps each app's source code.
- A Metabase where your agent builds each app. See [Choose where to build apps](#choose-where-to-build-apps).
- A [semantic layer](../data-modeling/semantic-layer/library.md) with the [published tables](../data-modeling/semantic-layer/published-tables.md) and metrics that your apps read. Your agent can publish tables and create metrics on a Metabase that's set to **Read-write** while it builds an app. See [Publish tables to your semantic layer](#publish-tables-to-your-semantic-layer).
- If your apps write data, a PostgreSQL or MySQL database with [data actions turned on](../data-modeling/data-actions.md#turn-on-data-actions-for-a-database). Only these databases support actions. An app that only shows data can read from any database that Metabase connects to, including over a read-only connection, and one app can read tables from several databases.

## Choose where to build apps

Your agent builds and ships each app from a Metabase that it logs in to. You can set this up in two ways:

- **A development Metabase and a production Metabase (recommended).** Set up two Metabases: one for trying things out, and one for the content that people rely on. Your agent builds each app on the development Metabase, where it can also publish tables and create metrics for the app. You review the app before it reaches production. To set this up, connect both Metabases to the same Git repository with [Git integration](../data-modeling/semantic-layer/git-integration.md): your development Metabase set to **Read-write**, and your production Metabase set to **Read-only**.
- **Only your production Metabase.** This setup has fewer steps, but each change that your agent ships goes to production without review. [Getting started with data apps](./getting-started.md) uses this setup.

The rest of this page uses a development Metabase and a production Metabase. Here's how an app gets from your agent to the people who open it:

![A flow diagram of the development to production workflow for a data app. An AI coding agent starts a local app preview, which reads and writes data through a development Metabase. The agent also pushes the app to a Git repository. If the development Metabase has changes to tables or metrics, it pushes those changes to the repository too. First, the development Metabase pulls the app's branch, and you check the app. Then you merge the branch, and a production Metabase pulls the app. You set permissions on the production Metabase, and people open the app.](https://cdn.metabase.com/docs/332e1f560fd194c5618cb88f672ff9f34e113b00bcabf0e2a4f7f3136bf4bbd8/data-app-flow.png)

To see how this works with only one Metabase, check out the [single Metabase workflow](./getting-started.md).

## Publish tables to your semantic layer

Your agent builds your app on the tables that are [published](../data-modeling/semantic-layer/published-tables.md) to your [semantic layer](../data-modeling/semantic-layer/library.md), so publish only trusted tables that are ready for analysis.

If your app needs a table that isn't published, your agent stops and tells you what's missing. How you publish depends on how your Metabase syncs with your Git repository:

- **No repository yet.** Ideally, publish your tables now, before you connect a repository. You can [publish the tables yourself](../data-modeling/semantic-layer/published-tables.md#publish-a-table-from-the-semantic-layer). Or start your agent in any folder, and ask it to create your semantic layer and publish the tables that your app needs.
- **Read-write** (Metabase can also write to the repository). Publish the tables yourself, or ask your agent to publish them. Your agent pushes the tables to the repository when it [ships the app](#ship-the-app-to-your-development-metabase).
- **Read-only** (Metabase only reads from the repository). You can't change your semantic layer in Metabase directly. You (or your agent) can only change the semantic layer via Git integration.

## What a data app can read and write

A data app runs with the permissions of the person who opens it. Their [data permissions](../permissions/data.md), including [row and column security](../permissions/row-and-column-security.md), apply to everything the app reads from Metabase. If row and column security applies to a person on any table in a database, that person can't run the app's actions on that database.

A live app can run only the questions in its own collection. The app's code can also run unsaved queries on the results of those questions, like a filter or a summary. The app can't query tables, [segments](../data-modeling/semantic-layer/segments.md), [measures](../data-modeling/semantic-layer/measures.md), or metrics directly. Tables and the metrics in your [semantic layer](../data-modeling/semantic-layer/library.md) can be sources for the app's questions. The app can also read table and field metadata, and the field values that the person who opens the app has access to.

The [preview on your computer](#preview-the-app-on-your-computer) runs the app's questions from the app's code, not from the app's collection. This means the preview can query tables directly, with their segments, measures, and metrics, but can't run saved questions.

An app can write data only through the actions in its own collection.

Your agent writes the questions and actions that the app needs in the app's code, and generates the app's collection with those items. The collection can hold only questions and actions. Items follow these rules:

- Questions must be built with the query builder, not SQL, and must start from a table. So a question in the collection can't start from another saved question or model, even one in the same collection. Questions also can't have explicit joins, custom columns, parameters, or more than one stage. But a question can use columns from linked tables through foreign keys, and the metrics in your semantic layer.
- Actions are table actions, which insert, update, or delete one row of a table by its primary key. Apps can't use SQL actions or model actions.
- Items in the collection can't be archived or made public. Questions in the collection can't be embedded.

Your agent follows these rules for you, but the rules limit what you can ask for. Some tips for guiding your agent:

- **Describe the result, not the SQL.** An app can't run SQL. So instead of pasting a query, ask for "revenue by month for each product category."
- **Name tables, not saved questions.** Instead of "Use our Weekly sales question," ask for "weekly sales from the Orders table." If the table isn't in your semantic layer, the agent stops and tells you what's missing.
- **Ask for columns from related tables.** "Show each order with its product's category" works if the Orders table has a foreign key to the Products table. Without a foreign key, the question can't get that column, because questions can't have explicit joins.
- **Ask for calculated values.** Like: "show each order's discount as a percentage", because the agent can calculate the value in the app's code.
- **Keep writes to one row.** "Let people edit a product" works. "Mark all of a customer's orders as refunded" doesn't, because an action changes only one row at a time.
- **Save settings with an action.** An app runs in a sandbox that blocks browser storage and cookies, so an app that remembers settings between visits must save them to a table with an action.
- **Ask for modals and links, not pop-ups.** The sandbox also blocks pop-up windows and browser dialogs, like `alert`.

The app's collection changes only when Metabase pulls it from your repository. You can't move the app's collection, move it to the trash, or make it official.

## Build an app on a development Metabase

For every step, from installing your tools to opening the app, check out [Getting started with data apps](./getting-started.md). That guide builds on one Metabase. With a development Metabase, do these things differently:

- **Log the CLI in to your development Metabase**, not your production Metabase.
- **Build each app on its own branch.** Ask your agent to create the branch on your development Metabase and in your clone, or [create a worktree](../data-modeling/semantic-layer/worktrees.md#create-a-worktree) for a new branch on your development Metabase and switch your clone to that branch. If you build on the branch that your production Metabase pulls from (by default, your main branch), the app goes to production without review.

The agent stops if the directory isn't a clone of the repository that your development Metabase syncs with, or if the clone isn't on the branch that your development Metabase tracks. See [what syncs with a data app](#what-syncs-with-a-data-app).

The agent creates the app in `data_apps/<slug>/`, and writes the app's code there, with the questions and actions that the app needs. Then the agent generates the app's collection in `collections/data_apps/`, and builds the app's bundle (the built app, up to 10 MiB). When the app is ready, ask the agent to ship it. The agent [ships the app](#ship-the-app-to-your-development-metabase) to your branch, and pulls the branch into your development Metabase, where the app opens at `/apps/<slug>`.

Until that pull, the app is only files in your clone. The agent reads from your development Metabase to see which tables and metrics it can use, but it doesn't create the app, its questions, or its actions there. Metabase creates them when it pulls the files.

To build, preview, and ship the app, the agent runs commands on your computer, like `mb`, `npm run build`, `npm run dev`, and `git`. Your agent might ask for your permission before it runs these commands.

To let other people open the app, [add their groups](./manage.md#choose-who-can-open-an-app). To take an app offline, [make it a draft](./manage.md#make-an-app-live-or-a-draft).

![The Permissions tab of the Store Explorer app, with two groups that can open the app, and an Add groups button](https://cdn.metabase.com/docs/089546e29ff783ebbd2f7975fb1d26f74bed39071a0cf2ef1853a5cf15d24043/data-app-permissions.png)

## Preview the app on your computer

> **The preview changes real data:** The preview runs the app's actions against the database connected to the Metabase that you build on. If that's your production data warehouse, the adds, edits, and deletes that you try out in the preview change your production data. Try out actions on rows that you add for testing.

The agent starts a preview of the app at a `localhost` address on your computer. The preview gets its data from the Metabase that you build on: your development Metabase, or your production Metabase if that's the only one you have. The preview runs the app's questions and actions from the app's code, so that Metabase doesn't need the app yet. Open the preview in your browser, and keep the tab open while the agent works: the agent reads the app's errors from the open preview. To start the preview again later, ask your agent.

In the preview, the app has a **Diagnostics** button, which shows the errors that the agent reads. The app in Metabase doesn't have this button.

The preview needs an admin [API key](../authentication/api-keys.md). The agent asks before it creates the key on the Metabase that you build on. Then the agent writes the key into a `.env.local` file that Git ignores, and deletes the key when it's done. If your session ends before the agent deletes the key, [delete the key](../authentication/api-keys.md#deleting-api-keys) yourself. The key's name starts with `data-app`. Since the preview uses an admin key, it shows what an admin can see, not what the app's viewers can see.

If your agent can't create the key, for example because its permission settings block it, [create an API key](../authentication/api-keys.md#create-an-api-key) in the **Administrators** group yourself. Then put it in a `.env.local` file at the root of your clone of the repository:

```text
DATA_APP_MB_URL=<the URL of the Metabase that you build on>
DATA_APP_MB_API_KEY=<your API key>
```

Delete the key when you no longer need the preview.

## Test the app

Your agent writes tests for the app while it builds the app, and runs them before it ships. The tests live with the app's source code in your repository, but they aren't part of the bundle that Metabase runs. An app has two kinds of tests:

| Tests            | What they check                                                                                      | What they need                                                      |
| ---------------- | ---------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------- |
| Unit tests       | Each component shows the right thing for the data it gets. The data is made up.                      | Nothing. Unit tests don't connect to Metabase.                      |
| End-to-end tests | In a real browser, each page opens, shows data, and responds to filters and links. The data is real. | The [preview's](#preview-the-app-on-your-computer) URL and API key. |

**Passing tests don't mean the numbers are right.** Your agent writes both the app and its tests, so if it misunderstands what you asked for, the tests can pass anyway. Before you ship, compare the app's key numbers with a metric or question that you trust, using the same filters and date range.

To check the numbers that the app reads, [test the metrics, segments, and other entities](../data-modeling/tools/tests.md) that the app depends on. To list those entities with their tests, run [`mb test coverage`](../cli/test.md#mb-test-coverage) with the app's ID, which [`mb data-app list`](../cli/data-app.md#mb-data-app-list) shows:

```sh
mb test coverage --id data-app:YOUR_APP_ID
```

To get more useful end-to-end tests, tell your agent what to check. For example:

```text
Test that when I filter the orders table by "refunded", refunded orders show up and paid orders don't.
```

If your agent built the app with a Metabase CLI earlier than 0.5.14, the app has no tests. Update the CLI, then ask your agent to add tests to the app.

To run the tests yourself, go to the app's directory, `data_apps/<slug>/`. The first time that you run the tests on a computer, install the app's packages, and the browser that the end-to-end tests use:

```sh
npm ci
npx playwright install chromium
```

The end-to-end tests start the preview if it isn't already running, so they need the preview's API key. Your agent deletes that key when it's done. To run the end-to-end tests after that, [create a key and put it in `.env.local`](#preview-the-app-on-your-computer) again.

> **End-to-end tests can change real data:** Like the preview, end-to-end tests run against the database connected to the Metabase that you build on. If you build on your production Metabase, that's your production data. Your agent should check an action's form without submitting it, unless you say that the tests can write to the database. Say so only if you can afford to change the data in that database.

Then run the tests:

```sh
npm run test:unit
npm run test:e2e
```

### Fix charts that fail after your Metabase's IDs change

The app's code stores the IDs of your tables, fields, and metrics. If you reset your Metabase or build on another one, charts can fail in the preview and the end-to-end tests. To update the IDs, ask your agent:

```text
Regenerate the schema of the orders-overview app from my Metabase, then run the app's tests.
```

### Run the tests in CI

To check each change before you merge it, run the tests in your repository's CI, like GitHub Actions. Unit tests need only a [version of Node.js that data apps support](#requirements-for-data-apps). End-to-end tests also need to connect to a Metabase:

1. On the Metabase that you build on, [create an API key](../authentication/api-keys.md#create-an-api-key) in the **Administrators** group. Use a separate key for CI.
2. In the CI job, set these environment variables:
   - `DATA_APP_MB_URL`: The URL of the Metabase that you build on. The job must be able to reach this URL. A different Metabase won't work, because the tests use this Metabase's IDs for tables, fields, and metrics.
   - `DATA_APP_MB_API_KEY`: The API key. Save the key as a secret in your CI provider, and set the variable from the secret.

3. Have the job run these commands in the app's directory:

   ```sh
   npm ci
   npm run typecheck
   npm run test:unit
   npx playwright install --with-deps chromium
   npm run test:e2e
   ```

**The API key gives full admin access to your Metabase**, so make the secret available only to people and jobs that you trust with that access. If you can't do that, run only the unit tests in CI.

## Ship the app to your development Metabase

Your data apps reach Metabase through your Git repository. When the app is ready, tell your agent:

```text
Ship the app to my development Metabase.
```

The agent does these steps for you, for a new app and for each change to an app:

1. If your development Metabase has changes to synced content that the app reads, like a table that your agent just published, [push your changes](../data-modeling/semantic-layer/git-integration.md#pushing-changes-to-git) to the app's branch. Then pull the branch in your local clone.
2. Commit the app's directory, `data_apps/<slug>/`, and the `collections/data_apps/` directory, which holds the app's collection, together, and push the branch.
3. On your development Metabase, [pull the changes](../data-modeling/semantic-layer/git-integration.md#pulling-changes-from-git).

Then check the app at `/apps/<slug>` on your development Metabase.

## Move the app to production

After you check the app on your development Metabase, and [its tests pass](#test-the-app), do these steps yourself:

1. Merge your branch into the branch that your production Metabase pulls from, for example with a [pull request](../data-modeling/semantic-layer/git-integration.md#step-4-create-a-pull-request).
2. On your production Metabase, [pull the changes](../data-modeling/semantic-layer/git-integration.md#pulling-changes-from-git). If [automatic pulls](../data-modeling/semantic-layer/git-integration.md#pulling-changes-automatically) are on, your production Metabase pulls the changes on its own within five minutes.
3. The first time that you move an app to production, [add the groups](./manage.md#choose-who-can-open-an-app) that can open the app on your production Metabase. Then check the **Data access** column on the app's **Permissions** tab. If it says **Missing N tables**, [give the group access to those tables](./manage.md#check-that-groups-can-see-the-apps-data).

Metabase doesn't sync an app's group access or its [status](./manage.md#make-an-app-live-or-a-draft) (live or draft), so each Metabase keeps its own. The first pull creates the app on your production Metabase as live, and only admins can open it until you add groups there. Later pulls keep the app's status on production, so you can make the app a draft on production without changing it on development.

Your production Metabase also needs the tables and metrics that the app reads. They go to production with the app when you pull in the changes from the repo via Git integration. If your app uses actions, you must [turn on data actions](../data-modeling/data-actions.md#turn-on-data-actions-for-a-database) on the production databases that the app writes to.

## What syncs with a data app

Metabase pulls the app's manifest, its bundle, and its collection with its questions and actions. Pulls ignore the app's source code. You (or your agent) commit all of these to your repository:

- `data_apps/<slug>/data_app.yaml` is the app's manifest, with the app's slug, name, description, data apps version, bundle path, and [allowed hosts](#let-an-app-fetch-data-from-other-sites).
- `data_apps/<slug>/dist/index.js` is the app's bundle.
- The rest of `data_apps/<slug>/` is the app's source code.
- `collections/data_apps/` holds the collections of all your apps. This app's collection is `data_app__<slug>.yaml` and the `data_app__<slug>/` directory.

When your agent builds the app, it writes the bundle to `dist/index.js`. Commit the bundle with the app's collection: the bundle runs the questions and actions in the collection, so a bundle without them fails. The `.gitignore` files in your repository keep `node_modules/` and `.env.local` out of it. In the manifest, you can edit the app's `name`, `description`, and `allowed_hosts`. Don't edit the rest of the manifest, the bundle, or the collection by hand.

## Change a data app

Start your agent in your local clone of your Git repository, and tell it what to change. For example:

```text
Create a new branch from main on my development Metabase and in this clone. Then add a filter by product category to the orders-overview app, and ship the app to my development Metabase.
```

Then [move the app to production](#move-the-app-to-production).

To set up the branch yourself before you start your agent:

1. On your development Metabase, [check out the main branch](../data-modeling/semantic-layer/worktrees.md#switch-worktrees), and [pull the changes](../data-modeling/semantic-layer/git-integration.md#pulling-changes-from-git). Then [create a worktree](../data-modeling/semantic-layer/worktrees.md#create-a-worktree) for the change.
2. In your local clone of your Git repository, pull the latest changes, and switch to the new branch.

Your repository keeps each version of the app, with the bundle and the source code that it was built from. To go back to an earlier version, revert the change in your repository, merge the revert, and pull the changes into your Metabases. If two people change the same app on different branches, the app's bundle and collection conflict when you merge the second branch. Merge the source code, and ask your agent to generate the collection and build the app again.

Any admin can change an app from their own computer. Git doesn't keep the app's packages (`node_modules/`) or the preview's API key (`.env.local`), so the agent installs the packages and creates a new API key on each computer.

To have an owner review each change to an app, add the app's directory, `data_apps/<slug>/`, to your Git host's code owners file, like GitHub's `CODEOWNERS` file.

### Fix an app after a Metabase upgrade

Most Metabase upgrades don't change your apps. But if an upgrade makes a breaking change to data apps, apps that were built for the older version of data apps stop opening, and show as **outdated** in the [list of data apps](./manage.md). To fix an app, ask your agent to migrate the app to the current version of data apps, build it again, and [ship it to your development Metabase](#ship-the-app-to-your-development-metabase). Then [move it to production](#move-the-app-to-production).

## Let an app fetch data from other sites

A data app runs in a sandbox, so by default the app can't make network requests to other sites. To let an app get data from a site, add the site's origin to `allowed_hosts` in the app's manifest, `data_apps/<slug>/data_app.yaml`:

```yaml
allowed_hosts:
  - https://api.example.com
```

Then [ship the change](#ship-the-app-to-your-development-metabase), and [move it to production](#move-the-app-to-production). Your agent can also change the list for you.

The app can then get data from the site, and send data to it, with `fetch`, but not with `XMLHttpRequest` or `WebSocket`, which the sandbox blocks. `fetch` can use any HTTP method, so an app can write to a REST API, for example with a `POST` request. But the app can't hold an API key, so the API has to accept the request without one. See [Exclude any API keys from your app](#exclude-any-api-keys-from-your-app). The app can also show the site's images. On your Metabase, but not in the preview, the app can embed the site's pages and submit forms to the site.

An origin can't have a path. An origin that starts with `*.`, like `https://*.example.com`, matches subdomains, but not the domain itself. A site's images on another host need their own entry.

The site must also let other sites read its responses. `allowed_hosts` lets the app send a request, but the browser blocks the response unless the site sends [CORS headers](https://developer.mozilla.org/en-US/docs/Web/HTTP/Guides/CORS). Some APIs send these headers only when you ask: the Wikipedia API, for example, needs `origin=*` in the URL.

The sandbox also blocks `DOMParser`, so an app can't parse HTML the usual way. If you can, get JSON from the site's API instead. If the site only has HTML, your agent has to parse the HTML as text. Metabase charts show only Metabase questions, so your agent also has to draw any charts of data from other sites.

Allow only sites that you trust, because the app can send a site any data that the person who opens the app can see. Metabase permissions don't apply to data from other sites.

### Exclude any API keys from your app

Requests to external sites goes from the browser of the person who opens the app, not from Metabase. So that person's browser must be able to reach the site, and **the app has no safe place for an API key**: a key in the app's code goes into the app's bundle, and the bundle goes to your repository and to _each person who opens the app._ If a site's API needs a key, load the site's data into a database that Metabase connects to instead, and build the app on those tables.

## Let people download part of an app as a PDF

Ask your agent for a button that downloads part of the app, like a report, as a PDF. For example:

```text
Add a "Download PDF" button to the orders-overview app that saves the monthly report section as monthly-report.pdf.
```

The app's sandbox blocks what PDF libraries need to create and download a file. Instead, your agent can use the `exportToPdf` function from the modular embedding SDK:

```tsx
import { exportToPdf } from "@metabase/embedding-sdk-react/data-app";
import { useRef } from "react";

export function MonthlyReport() {
  const reportRef = useRef<HTMLDivElement>(null);

  const handleDownload = async () => {
    if (reportRef.current) {
      await exportToPdf(reportRef.current, { fileName: "monthly-report.pdf" });
    }
  };

  return (
    <div>
      <button type="button" onClick={handleDownload}>
        Download PDF
      </button>
      <div ref={reportRef}>
        <section>Revenue</section>
        <section>Orders</section>
      </div>
    </div>
  );
}
```

The PDF is an image of the element that you pass to `exportToPdf`, so people can't select its text. Metabase splits long content into pages between the element's children, or between the rows of a Metabase table.

Call `exportToPdf` from a click handler. If the person hasn't just clicked something, `exportToPdf` throws an error.

## Have fun

Ask your agent for any style you like. You can even travel through time:

![A data app styled like a retro black-and-white desktop app, with a File menu and a table of products](https://cdn.metabase.com/docs/2f496b490e3d01c60877418ee3c9d6d7429d966e33904a8fcfc1a9781102c370/data-app-retro.png)
