---
title: Git integration
description: Version control your Library, transforms, and other collections in Git, and publish them from a development Metabase to a read-only production Metabase.
redirect_from:
  - /docs/latest/installation-and-operation/remote-sync
  - /docs/latest/data-modeling/semantic-layer/remote-sync
---

# Git integration

{% include plans-blockquote.html feature="Git integration" %}

Git integration stores your [Library](./library.md), [transforms](../transforms/transforms-overview.md), and the other collections you choose in a Git repository. You develop this content in a development Metabase, push it to Git, review it in a pull request, and a read-only production Metabase pulls in the merged result.

Git integration syncs:

- The Library: published tables (with their metadata, segments, and measures), metrics, [data apps](../../data-apps/build.md#what-syncs-with-a-data-app), SQL snippets, [data actions](../data-actions.md), and the glossary.
- Transforms: their tags, tests, folders, and Python libraries.
- [Other collections](#syncing-other-collections) you choose: their questions, models, dashboards, documents, timelines, and events.

Metabase doesn't sync any of your data. All Metabase stores in Git are [YAML files](../../installation-and-operation/serialization.md#example-of-a-serialized-question) that describe your analytics content. Your actual data stays in your databases and never leaves your Metabase.

## How Git integration works

Here's a basic Git integration workflow:

1. In your development Metabase (set to **Use git-backed version control**), publish a table or create a metric in the Library, or build a dashboard in a synced collection.
2. From the development Metabase, push the change to a Git branch.
3. Open a pull request for review.
4. Merge the pull request to your main branch.
5. Your production Metabase (set to **Publish from Git**) pulls in the change.

Two Metabases that point at the same branch share the same Library. A new Metabase has nothing to push, so its first pull doesn't conflict.

## Treat write access to your repository like admin access

When a Metabase pulls from your repository, it loads the YAML files on its branch _without_ checking who wrote them. Anyone who can push to that branch can change that Metabase's synced content. When [automatic pulls](#pulling-changes-automatically) are on, changes merged to the branch show up in your Metabase within minutes, and no one in Metabase approves them first.

Your repository can't change users, groups, or permissions, because those [don't sync](#what-metabase-syncs). But when a pull creates a new collection, that collection gets the same permissions as its parent.

## Key concepts

### Git integration has two modes for different roles

- **Use git-backed version control, for your development Metabase.** Create and edit Library content, transforms, and the content of other synced collections. You can [push](#pushing-changes-to-git) and [pull](#pulling-changes-from-git) changes to and from your repository. To have multiple people work on different branches in the same Metabase, use [worktrees](#worktrees).
- **Publish from Git, for your production Metabase.** Metabase only [pulls](#pulling-changes-from-git) changes, typically from your main branch. Each pull replaces your Metabase's synced content with the content on the branch. You can't edit content in the Library or other synced collections, create segments or measures on published tables, or edit transforms. By default, Metabase [pulls changes automatically](#pulling-changes-automatically) every five minutes. Keep your production Metabase set to **Publish from Git** so that every change goes through Git.

### Content is stored as YAML files

Git integration stores your content as [YAML files](../../installation-and-operation/serialization.md#example-of-a-serialized-question) in your Git repository. Each published table, metric, transform, and item in a synced collection becomes a YAML file that can be reviewed in pull requests and versioned like code.

### Git integration syncs metadata for published tables only

For tables that you publish to the Library, Git integration syncs the metadata you set in Metabase, including display names, descriptions, visibility settings, and field settings like semantic types. Metadata for tables that aren't published doesn't sync. To version metadata for all your tables, use [serialization](../../installation-and-operation/serialization.md) instead.

### One main branch

Each Metabase syncs with one main branch, which is what people see by default. To work on other branches without changing what other people see, use [worktrees](#worktrees).

### Protect the main branch

When your Metabase is set to **Use git-backed version control**, you can turn on **Protect the main branch**. When you protect the main branch, you can't edit synced content on the main branch directly. Instead, you must make changes in [worktrees](#worktrees) and merge your changes into the main branch through a pull request.

## Setting up Git integration

You'll need to be an admin to set up Git integration.

1. [Set up a repository to store your content](#1-set-up-a-repository-to-store-your-content)
2. [Create a token for your development Metabase](#2-create-a-token-for-your-development-metabase)
3. [Connect your development Metabase to your repository](#3-connect-your-development-metabase-to-your-repository)
4. [Push your changes to your repository](#4-push-your-changes-to-your-repository)
5. [Create a token for your production Metabase](#5-create-a-token-for-your-production-metabase)
6. [Connect your production Metabase to your repository](#6-connect-your-production-metabase-to-your-repository)

### 1. Set up a repository to store your content

Before you connect Metabase to your Git repository, create a new repository. Supported providers include:

- [GitHub](https://docs.github.com/en/repositories/creating-and-managing-repositories/creating-a-new-repository)
- [GitLab](https://docs.gitlab.com/user/project/index.html#create-a-blank-project)
- [Bitbucket](https://support.atlassian.com/bitbucket-cloud/docs/create-a-repository/)
- [Local repo](#local-file-repositories): a bare git repo on your own filesystem.

Initialize the repo with a README.md.

Anyone who can push to this repository can change content in your synced Metabases, so [limit who has write access](#treat-write-access-to-your-repository-like-admin-access).

### 2. Create a token for your development Metabase

> Skip this step if you're using a [local repo](#local-file-repositories).

Create a personal access token with read and write repository access. Copy the token immediately; you won't be able to see the token again.

- **GitHub**: Create a [fine-grained personal access token](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/managing-your-personal-access-tokens) with **Contents: Read and write** and **Metadata: Read-only** permissions.
- **GitLab**: In **User Settings** > **Personal access tokens**, [create a token](https://docs.gitlab.com/user/profile/personal_access_tokens/) with **read_repository** and **write_repository** scopes. Tokens have an expiration date (your admin may set a maximum lifetime).
- **Bitbucket**: In your Bitbucket repository, go to **Repository settings** > **Security** > **Access tokens** and click **Create access token**. Give it a name and, under **Scopes**, select:

  - **Repositories**: **Read** and **Write**
  - **Pull requests**: **Read** and **Write**

  Click **Create** and copy the token immediately, you can't view the token again after closing the dialog.

  The created token must have these scopes (visible in the **View access token** dialog after creation):

  - `repository`
  - `repository:write`
  - `pullrequest`
  - `pullrequest:write`

### 3. Connect your development Metabase to your repository

You can set any Metabase to **Use git-backed version control**. We also offer [Development instances](../../installation-and-operation/development-instance.md) that you can use for Git integration or any other kind of development.

In the Metabase that you use for development:

1. Go to **Admin** > **Settings** > **Git integration**. You can also click **Set up git integration** at the bottom of the Data Studio sidebar.

2. Under **How do you want to sync with git?**, select **Use git-backed version control**. Metabase selects **Publish from Git** by default.

3. Enter your repository URL:

   - For example, `https://github.com/your-org/your-repo` or `https://bitbucket.org/your-workspace/your-repo` (note the `https`). The repository must already exist and be initialized with at least one commit.

4. Add your access token:

   - Paste the personal access token (PAT) you created earlier. Make sure the token has [read and write permissions](#2-create-a-token-for-your-development-metabase). Metabase encrypts your token before storing it.

5. Test the connection:

   - Click **Test connection** to check whether Metabase can reach your repository. If the connection fails, make sure your token has the appropriate permissions and hasn't expired. If you copied the token incorrectly, generate a new one.
   - Metabase also checks the connection when you save your settings.

6. Choose what to sync:

   - Find **Collections to sync**. In Admin, expand **Advanced** to see it. Metabase always syncs the Library and transforms.
   - To version questions, models, dashboards, and documents, turn on the toggle for the collections that hold them. See [Syncing other collections](#syncing-other-collections).
   - If you turn on **Protect the main branch**, Metabase hides **Collections to sync**.

7. Click **Set up git integration**.

Setting up Git integration doesn't create the Library. If your development Metabase doesn't have a Library yet, [create the Library](./library.md#create-the-library).

Metabase marks synced content as official by default. To change this setting, see [Marking synced content as official](#marking-synced-content-as-official).

### 4. Push your changes to your repository

Once you've added content to your Library, a yellow dot appears next to the Library section that changed (for example, **Semantic layer**), indicating uncommitted changes.

1. At the top of the Data Studio sidebar, click the branch name and select **Push changes**.

2. (Optional) Describe your changes (e.g., "Published the Mammoth Populations table").

3. Click **Push** to commit and push your changes to your repository.

Check your repository. You should see a `collections` folder with the Library and a `databases` folder with your published tables.

By default, you push to your repository's main branch. To push to a different branch, [create a worktree](#create-a-worktree).

### 5. Create a token for your production Metabase

Create a personal access token with read-only repository access. Copy the token immediately; you won't be able to see the token again.

- **GitHub**: Create a [fine-grained personal access token](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/managing-your-personal-access-tokens) with **Contents: Read-only** and **Metadata: Read-only** permissions.
- **GitLab**: In **User Settings** > **Personal access tokens**, [create a token](https://docs.gitlab.com/user/profile/personal_access_tokens/) with **read_repository** scope only.
- **Bitbucket**: In your Bitbucket repository, go to **Repository settings** > **Security** > **Access tokens** and click **Create access token**. Under **Scopes**, select:

  - **Repositories**: **Read**
  - **Pull requests**: **Read**

  Leave Write and all other scope groups unchecked. Click **Create** and copy the token immediately.

  The created token must have these scopes (visible in the **View access token** dialog after creation):

  - `repository`
  - `pullrequest`

### 6. Connect your production Metabase to your repository

In your production Metabase:

1. Go to **Admin** > **Settings** > **Git integration**.

2. Under **How do you want to sync with git?**, make sure **Publish from Git** is selected. Metabase selects this option by default.

3. Enter your repository URL:

   - Use the same repository as your development Metabase, for example, `https://github.com/your-org/your-repo` (note the `https`).

4. Add your access token:

   - Paste the read-only personal access token you created for this production Metabase.

5. Test the connection:

   - Click **Test connection** to check whether Metabase can reach your repository. If the connection fails, verify your token has the appropriate permissions and hasn't expired.
   - Metabase also checks the connection when you save your settings.

6. Click **Set up git integration**.

7. To sync content from your repository, expand **Advanced** and click **Pull changes now**.

If your production Metabase already has synced content, Metabase shows an **Existing content may be overwritten** warning. When you save, Metabase replaces your existing synced content with the content in the repository.

By default, Metabase checks the branch for changes every five minutes. To stop automatic pulls, expand **Advanced** and turn off **Pull changes automatically**.

Metabase also marks synced content as official by default. To change this setting, see [Marking synced content as official](#marking-synced-content-as-official).

A Metabase set to **Publish from Git** doesn't create a Library of its own. It gets the Library from the pull.

At this point, you should be all set up. Exit Admin, then reload your browser. You should see the Library in your production Metabase.

On self-hosted Metabases, you can also set up Git integration on a production Metabase with environment variables.

- [`MB_GIT_SYNC_URL`](../../configuring-metabase/environment-variables.md#mb_git_sync_url)
- [`MB_GIT_SYNC_TYPE`](../../configuring-metabase/environment-variables.md#mb_git_sync_type). Use `read-only` for **Publish from Git** and `read-write` for **Use git-backed version control**.
- [`MB_GIT_SYNC_TOKEN`](../../configuring-metabase/environment-variables.md#mb_git_sync_token)
- [`MB_GIT_SYNC_BRANCH`](../../configuring-metabase/environment-variables.md#mb_git_sync_branch)
- [`MB_GIT_SYNC_AUTO_IMPORT`](../../configuring-metabase/environment-variables.md#mb_git_sync_auto_import)
- [`MB_GIT_SYNC_AUTO_IMPORT_RATE`](../../configuring-metabase/environment-variables.md#mb_git_sync_auto_import_rate)

The earlier `MB_REMOTE_SYNC_*` variable names still work.

## Syncing transforms

Git integration versions your [transforms](../transforms/transforms-overview.md), including their tags, tests, folders, and Python libraries. Some things to keep in mind:

- **Jobs don't sync.** Each Metabase keeps its own jobs. Tag your transforms with the built-in hourly, daily, weekly, or monthly tags so the matching built-in jobs can run them on every Metabase, or create the jobs you need on each Metabase. On a new Metabase, the built-in jobs start disabled, and pulling transforms doesn't enable them. [Re-enable](../transforms/jobs-and-runs.md#re-enable-jobs) the jobs you need on each Metabase.
- **Built-in tags and the default `common.py` don't sync.** Only custom tags and Python libraries you've changed are tracked.
- **Transform syncing is all or nothing.** Metabase syncs your entire transforms namespace. You can't selectively sync specific transform folders.
- **You can't edit transforms on a Metabase that publishes from Git.** Keeping transforms read-only prevents unintended overwrites on subsequent pulls.
- **Use different databases for dev and production.** If you use transforms with Git integration, your development and production Metabases should connect to separate databases that share _identical_ schemas. If you use the same database for both, dev transforms would also change production data.

## Local file repositories

Git integration can point at a bare git repo on the same filesystem as your Metabase process, via a `file://` URL. Local repos come in handy for local development, especially alongside the [agent-driven development workflow](../../ai/agent-driven-development.md).

Create a bare git repo on the same filesystem as your Metabase process:

```sh
git init --bare /path/to/your-repo.git
```

Git integration needs at least one commit on the repository. To add one, clone the bare repo, make an empty commit, and push it:

```sh
git clone /path/to/your-repo.git seed && cd seed
git commit --allow-empty -m "init" && git push origin HEAD:main
```

A bare repo is required because Git integration pushes into it the same way it would push to a hosted remote. Non-bare repos refuse pushes to a checked-out branch.

### Point Metabase to your local repo

Use the `file://` scheme with an absolute path:

```
file:///absolute/path/to/your-repo
```

Note the three slashes: `file://` plus the leading `/` of the absolute path.

Leave the access token field blank. Local `file://` repositories don't need one.

If Metabase runs in Docker, you'll need to mount the directory as a volume and the **`file://` URL must use the container's path**, not the host path. Metabase's process runs inside the container and can only see paths visible from inside it.

With `docker-compose.yml`:

```yaml
services:
  metabase:
    image: metabase/metabase
    ports:
      - "3000:3000"
    volumes:
      - /Users/you/local-repo:/Users/you/local-repo
```

Then in Metabase, you'd enter:

```
file:///Users/you/local-repo
```

## An example dev-to-production workflow

Let's say your team wants to publish a new table and create a metric from it. Here's a workflow that ensures all production content goes through a review process.

### Step 1: Create a worktree

In your development Metabase, [create a worktree](#create-a-worktree) for a new branch, like `feature/megafauna-metric`.

### Step 2: Create content in your development Metabase

In Data Studio, publish the `Megafauna` table to the Library and add a measure to it. Create a metric called "Megafauna count" in the Library.

### Step 3: Push to your development branch

[Push your changes](#push-changes-from-a-worktree) to `feature/megafauna-metric` with a commit message like "Add a Megafauna table and metric".

### Step 4: Create a pull request

In your Git repository:

1. Create a pull request from your branch, `feature/megafauna-metric`, to the main branch `main`.
2. Review the changes to the YAML files representing your published table, measure, and metric.
3. Someone who knows what they're doing approves and merges the PR.

### Step 5: Production automatically updates

On your production Metabase:

1. Within five minutes, Metabase pulls the new commits on `main` (you can also manually pull the changes).
2. The published table and the "Megafauna count" metric appear in the Library.
3. The content is read-only (people can view and use it, but can't edit it).

## How the Library works with git-backed version control

### The Library in the UI

When the Library has unsynced changes, a yellow dot appears next to the Library section that changed (for example, **Semantic layer**). At the top of the Data Studio sidebar, click the branch name to push or pull changes.

In the main Metabase sidebar, the Library sections (Data and Metrics) show a sync icon to indicate that they are versioned.

### Moving and deleting Library content

When you remove content from the Library and push that change, Metabase also removes the content from your production Metabase when it syncs. This applies to moving content out of the Library or deleting it entirely.

Content in other Metabases that depended on this item may break, because the dependency is no longer in the Library.

### Library content must be self-contained

Everything an item in the Library needs must be synced too. For example, Metabase won't let you move a metric to a synced Library if the metric is built on a saved question or model. The Library can't hold questions or models, so build the metric on a table instead.

## What Metabase syncs

Git integration uses the same serialization format as the [Metabase CLI serialization feature](../../installation-and-operation/serialization.md), storing your content as YAML files in your Git repository.

**What syncs:**

- The Library's collection structure
- Published tables with their metadata, segments, and measures
- Metrics
- [Data apps](../../data-apps/build.md#what-syncs-with-a-data-app). Metabase syncs the app's manifest, bundle, and collection, but ignores the app's source code. You (or your agent) commit all of these to the same repository, including the source code, so that you can edit the app over time.
- SQL snippets
- [Data actions](../data-actions.md)
- The glossary
- Transforms, including tags, tests, folders, and Python libraries

If you [sync other collections](#syncing-other-collections), Metabase also syncs the questions, models, dashboards, documents, timelines, and events in those collections.

If a synced question, model, or metric has tests, Metabase syncs its tests with it.

**What doesn't sync:**

- Users, groups, and permissions
- Alerts and subscriptions
- Database connections (see [Synced content that uses a database your Metabase doesn't have](#synced-content-that-uses-a-database-your-metabase-doesnt-have))
- Transform jobs
- Built-in transform tags and the default `common.py`
- Personal collections, and any other collections you don't [choose to sync](#syncing-other-collections)
- Metadata for tables that aren't published to the Library
- A data app's live or draft status, and its group access

### Synced content that uses a database your Metabase doesn't have

Synced content points to databases by their display name, so give the database the same name on your development and production Metabases. If a pull brings in content that uses a database your Metabase doesn't have, Metabase creates a placeholder for that database, without connection details. In **Admin** > **Databases**, the placeholder's status is **Stubbed**. Questions and transforms that use the database can't run until an admin opens the stubbed database and enters its connection details. Once you save the connection details, the status changes to **Active**.

## Worktrees

A worktree is a working copy of your synced content. Each worktree is tied to one Git branch. With worktrees, multiple admins can work on different branches in the same Metabase at the same time.

Your Metabase has one main branch, which is what people see by default. To change the main branch, go to **Admin** > **Settings** > **Git integration** and expand **Advanced**. When you check out a worktree, only your view changes.

Only admins can use worktrees, but anyone with [write access to your repository](#treat-write-access-to-your-repository-like-admin-access) can create branches and push changes.

![The Worktrees page in Data Studio, with the main branch at the top and a list of worktrees below it. One worktree is marked as your checkout.](https://cdn.metabase.com/docs/445e574a0696ef73e749a3a55501ebbfeec0ce82105ce2d0725d18fbedc37f61/worktrees.png)

Worktrees are only available when your Metabase is set to **Use git-backed version control**. To switch to **Publish from Git**, you must delete your worktrees first.

### Create a worktree

Before you create a worktree, [push an initial commit](#4-push-your-changes-to-your-repository).

1. Go to **Data Studio** > **Worktrees** and click **New**.
2. In **Branch**, pick an existing branch or type the name of a new branch.
3. Click **Create worktree**.

Metabase checks out the worktree when you create it.

### Switch worktrees

1. Go to **Data Studio** > **Worktrees**.
2. Click the three-dot menu (**...**) next to a worktree and select **Check out**.

To switch back to the main branch, click **Check out** next to the main branch. Changes you haven't pushed stay in the worktree when you switch.

When you check out a worktree, Metabase pulls the latest changes from the worktree's branch in your repository. The worktree's branch name appears in the top navigation bar.

### What you see in a worktree

In a worktree, you see only synced content, which is the Library, transforms, and any [other collections you sync](#syncing-other-collections). To see other content, check out the main branch.

Items you create or change in a worktree are visible only in that worktree until you merge them into the main branch.

Multiple admins can check out the same worktree. Everyone on a worktree sees the same content, including changes that haven't been pushed.

### Push changes from a worktree

1. In the top navigation bar, click the branch name and select **Push changes**.
2. Review the list of changes.
3. (Optional) Enter a commit message.
4. Click **Push**.

![The Push changes dialog, with one added metric listed under Changes, a commit message field, and a Push button.](https://cdn.metabase.com/docs/40a8956e7905c6fffb54484627758e4ca32f52f3b0e46125829ee9686cdf26b0/worktree-push-changes.png)

Metabase commits your changes to the worktree's branch. To merge your changes into the main branch:

1. In your Git repository, open a pull request from the worktree's branch to the main branch.
2. Review the changes and merge the pull request.

After you merge, check out the main branch in Metabase and pull the changes. A production Metabase set to **Publish from Git** [pulls the merged changes automatically](#pulling-changes-automatically).

### Delete a worktree

Deleting a worktree discards the changes you haven't pushed. The branch stays in your repository.

1. Go to **Data Studio** > **Worktrees**.
2. Click the three-dot menu (**...**) next to a worktree and select **Delete**.
3. Click **Delete worktree**.

### Limitations

A worktree isolates your content, not the data in your database. Some features are unavailable while you're in a worktree.

- You can't write to your database. This includes running transforms, running data actions, editing table data, and uploading CSV files.
- You can't make some changes in Admin, including adding people, creating tenants, adding or editing database connections, granting collection permissions, changing caching settings, and changing the Git integration settings. Check out the main branch first.
- You can't create alerts or subscriptions.
- Usage analytics is unavailable.

## Pushing changes to Git

You can only push changes from a Metabase that's set to **Use git-backed version control**.

### Committing and pushing your changes

When you make changes to the Library or to transforms, a yellow dot appears next to the section that changed (indicating uncommitted changes). To commit and push your changes:

1. At the top of the Data Studio sidebar, click the branch name and select **Push changes**.
2. (Optional) Describe your changes.
3. Click **Push** to push your changes to Git.

If you're in a worktree, Metabase pushes to the worktree's branch. Otherwise, Metabase pushes to the main branch.

If the branch changed since your last sync, Metabase asks how to handle the branch's changes before it pushes yours:

- **Merge the branch changes and push.** If there are merge conflicts, Metabase lists the content that changed in both your Metabase and the repository.
- **Overwrite the branch with your content.** Metabase replaces the branch's content with yours, and lists the branch changes that the push discards.

## Pulling changes from Git

You can pull changes in either mode.

If your Metabase is set to **Use git-backed version control**, click the branch name at the top of the Data Studio sidebar and select **Pull changes**. Metabase imports the latest content from Git.

If you're in a worktree, Metabase pulls from the worktree's branch. Otherwise, Metabase pulls from the main branch.

If your Metabase is set to **Publish from Git**, go to **Admin** > **Settings** > **Git integration**, expand **Advanced**, and click **Pull changes now**.

If changes don't appear after pulling:

- Verify you're on the correct branch.
- Hard refresh your browser (Cmd/Ctrl + Shift + R).
- If you encounter sync errors, review error messages in the sync dialog, manually resolve conflicts in your Git repository, then pull again.

### Handling unsynced changes when you pull

If you have changes you haven't pushed when you pull, Metabase asks what to do with them:

- **Keep my changes.** Metabase pulls the latest content and keeps your changes on top of it.
- **Discard my changes.** Metabase pulls the latest content and discards the changes you haven't pushed.

When in doubt, keep your changes. That way you won't lose any work.

### Pulling changes automatically

When your Metabase is set to **Publish from Git**, Metabase checks your branch for changes every five minutes and pulls them. Automatic pulls are on by default.

To turn automatic pulls off or on:

1. Go to **Admin** > **Settings** > **Git integration**.
2. Expand **Advanced**.
3. Turn **Pull changes automatically** off or on.

You can also [pull changes manually](#pulling-changes-from-git) at any time.

## Syncing other collections

The Library can't hold questions, models, dashboards, or documents. To version them, sync the collections that hold them.

In your development Metabase:

1. Go to **Admin** > **Settings** > **Git integration** and expand **Advanced**.
2. Under **Collections to sync**, turn on the toggle for each collection you want to version. The list has the top-level collections in Our analytics. If you use tenants, it also has your [shared tenant collections](../../embedding/tenants.md#collection-types). Metabase hides the list when **Protect the main branch** is on.
3. Click **Save changes**.
4. [Push your changes](#committing-and-pushing-your-changes).

Your production Metabase gets these collections when it pulls, and they're read-only there. You can't change which collections sync on a Metabase set to **Publish from Git**.

If a collection uses items from a collection that isn't synced, Metabase shows you what's missing when you save. You can sync those collections from there. See [Items in synced collections must be self-contained](#items-in-synced-collections-must-be-self-contained).

### Items in synced collections must be self-contained

The same rule that applies to the [Library](#library-content-must-be-self-contained) applies to any synced collection. Everything a dashboard or question needs must be inside one of the synced collections. This includes:

- Questions that reference other questions
- Dashboards with questions
- Click behaviors linking to other items
- Filters that pick values from other questions
- @ mentions of other items in documents

### Moving and deleting content in synced collections

When you remove content from a synced collection and push that change, Metabase also removes the content from your production Metabase when it syncs. This applies to moving content out of a synced collection or deleting it entirely.

Content in other Metabases that depended on this item may break, because the dependency is no longer in a synced collection.

### Making sub-collections appear at the top level

Sometimes you might want synced content to appear at the top level of your navigation rather than nested under a synced collection. If you use [Tenants](../../embedding/tenants.md), you can accomplish that with synced shared collections.

If you aren't using tenants, you can use permissions to control how the collection hierarchy appears to different groups.

1. **Organize content in sub-collections of your synced collection**. For example, you might have `Analytics/Mammoth Statistics` and `Analytics/Giant Sloth Statistics`.

2. In your production Metabase, **set up permissions for embedded groups:** Groups should have:
   - **No view access** to the top-level synced collection itself
   - **View access** to specific sub-collections within the synced collection

For groups with these permissions, the sub-collections they can access appear at the top level of navigation, as if they were root-level collections. They won't see the top-level synced collection that you have in your development Metabase.

What you see in your development Metabase:

```
Collections
└── Analytics
    ├── Mammoth Statistics
    ├── Giant Sloth Statistics
```

What embedding groups see in your production Metabase (with no access to Analytics, but access to Mammoth Statistics and Giant Sloth Statistics):

```
Collections
├── Mammoth Statistics
└── Giant Sloth Statistics
```

## Marking synced content as official

Metabase can treat synced content as your official content. The **Mark synced content as official** setting is on by default when you set up Git integration for the first time. If you upgrade to Metabase 66 with Git integration already set up, and your Metabase has an Official collection or a verified item, Metabase turns the setting off so your existing official content stays official.

To change this setting:

1. Go to **Admin** > **Settings** > **Git integration**.
2. Expand **Advanced**.
3. Turn **Mark synced content as official** on or off.
4. Click **Save changes**.

When you turn **Mark synced content as official** on:

- Your synced collections appear in the **Official collections** section of the navigation sidebar.
- Collections that admins mark as [Official](../../exploration-and-organization/collections.md#official-collections) appear as regular collections.
- [Content verification](../../exploration-and-organization/content-verification.md) is hidden. Verified items lose their checkmark, and the **Verify this item** option is removed.
- Search and Metabot treat synced content as your official content. Synced content is more likely to show up at the top of search results, and Metabot's [Verified or curated content](../../ai/settings.md#verified-or-curated-content) setting limits Metabot to synced content and the Library.

When the setting is off, synced collections appear in the **Collections** section, and Official collections and content verification work as usual.

If you turn off Git integration, Metabase turns the setting back on.

## Turning off Git integration

To turn off Git integration:

1. Go to **Admin** > **Settings** > **Git integration**.
2. Expand **Advanced** and click **Turn off git integration**.
3. In the confirmation dialog, click **Turn off**.

When you turn off Git integration:

- Metabase clears all Git integration settings, including the repository URL, access token, and branch information.
- Your Library, transforms, and any other synced content remain in your Metabase (they're not deleted).
- Synced collections become regular collections that you can edit like any other collection.
- Metabase deletes your worktrees, including changes you haven't pushed.
- You can turn Git integration back on later by reconnecting to a repository, but any changes you make while it's off can be overwritten when you sync again.

## Migrating existing content to Git integration

If you already have content in your Metabase, you can adopt Git integration gradually. Where the content goes depends on what it is:

- **Tables and metrics**: Publish the tables and move the metrics into the Library. These metrics can't depend on saved questions or models, since [Library content must be self-contained](#library-content-must-be-self-contained).
- **Questions, models, dashboards, and documents**: The Library can't hold these. To version them, [sync their collections](#syncing-other-collections). Everything they need must be in a synced collection too. See [Items in synced collections must be self-contained](#items-in-synced-collections-must-be-self-contained).

Content you don't sync stays as it is, and you can keep working with it normally.

### If you already have a repo with serialized Metabase data

Keep doing what you're doing.

If you want to switch fully to Git integration, we recommend starting with a new repo:

1. In a Metabase that's set to **Use git-backed version control**, [create a worktree](#create-a-worktree) for a new branch.
2. Import your data to your Metabase with the serialization command as you normally would.
3. Publish the tables and move the metrics you want to sync into the Library, and [sync the collections](#syncing-other-collections) that hold your other content.
4. Push up your changes to the new repo.

Git integration only syncs metadata for published tables. If you import and export [table metadata](../metadata/metadata-editing.md) for other tables, stick with serialization.

## Further reading

- [Library](./library.md)
- [Transforms](../transforms/transforms-overview.md)
- [Serialization](../../installation-and-operation/serialization.md)
