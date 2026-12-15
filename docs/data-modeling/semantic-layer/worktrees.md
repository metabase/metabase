---
title: Worktrees
summary: Work on different Git branches in the same Metabase at the same time. Each worktree is a working copy of your synced content that's tied to one branch.
---

# Worktrees

{% include plans-blockquote.html feature="Git integration" %}

A worktree is a working copy of your synced content. Each worktree is tied to one Git branch. With worktrees, multiple admins can work on different branches in the same Metabase at the same time.

Your Metabase has one main branch, which is what people see by default. To change the main branch, go to **Admin** > **Settings** > **Git integration** and expand **Advanced**. When you check out a worktree, only your view changes.

Only admins can use worktrees, but anyone with [write access to your repository](./git-integration.md#treat-write-access-to-your-repository-like-admin-access) can create branches and push changes.

![The Worktrees page in Data Studio, with the main branch at the top and a list of worktrees below it. One worktree is marked as your checkout.](https://cdn.metabase.com/docs/445e574a0696ef73e749a3a55501ebbfeec0ce82105ce2d0725d18fbedc37f61/worktrees.png?w=2488&h=1270)

Worktrees are part of [Git integration](./git-integration.md). They're only available when your Metabase is set to **Use git-backed version control**. To switch to **Publish from Git**, you must delete your worktrees first.

## Create a worktree

Before you create a worktree, [push an initial commit](./git-integration.md#4-push-your-changes-to-your-repository).

1. Go to **Data Studio** > **Worktrees** and click **New**.
2. In **Branch**, pick an existing branch or type the name of a new branch.
3. Click **Create worktree**.

Metabase checks out the worktree when you create it.

## Switch worktrees

1. Go to **Data Studio** > **Worktrees**.
2. Click the three-dot menu (**...**) next to a worktree and select **Check out**.

To switch back to the main branch, click **Check out** next to the main branch. Changes you haven't pushed stay in the worktree when you switch.

When you check out a worktree, Metabase pulls the latest changes from the worktree's branch in your repository. The worktree's branch name appears in the top navigation bar.

## What you see in a worktree

In a worktree, you see only synced content, which is the Library, transforms, and any [other collections you sync](./git-integration.md#syncing-other-collections). To see other content, check out the main branch.

Items you create or change in a worktree are visible only in that worktree until you merge them into the main branch.

Multiple admins can check out the same worktree. Everyone on a worktree sees the same content, including changes that haven't been pushed.

## Push changes from a worktree

1. In the top navigation bar, click the branch name and select **Push changes**.
2. Review the list of changes.
3. (Optional) Enter a commit message.
4. Click **Push**.

![The Push changes dialog, with one added metric listed under Changes, a commit message field, and a Push button.](https://cdn.metabase.com/docs/40a8956e7905c6fffb54484627758e4ca32f52f3b0e46125829ee9686cdf26b0/worktree-push-changes.png?w=1002&h=584)

Metabase commits your changes to the worktree's branch. To merge your changes into the main branch:

1. In your Git repository, open a pull request from the worktree's branch to the main branch.
2. Review the changes and merge the pull request.

After you merge, check out the main branch in Metabase and pull the changes. A production Metabase set to **Publish from Git** [pulls the merged changes automatically](./git-integration.md#pulling-changes-automatically).

## Delete a worktree

Deleting a worktree discards the changes you haven't pushed. The branch stays in your repository.

1. Go to **Data Studio** > **Worktrees**.
2. Click the three-dot menu (**...**) next to a worktree and select **Delete**.
3. Click **Delete worktree**.

## Limitations

A worktree isolates your content, not the data in your database. Some features are unavailable while you're in a worktree.

- You can't write to your database. This includes running transforms, running data actions, editing table data, and uploading CSV files.
- You can't make some changes in Admin, including adding people, creating tenants, adding or editing database connections, granting collection permissions, changing caching settings, and changing the Git integration settings. Check out the main branch first.
- You can't create alerts or subscriptions.
- Usage analytics is unavailable.
