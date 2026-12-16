---
title: Developing Metabase documentation
summary: Preview docs as you write them, add images, check for broken links, and regenerate the pages that are built from source.
---

# Developing Metabase documentation

## Linting markdown links

To check the links in the [docs](../) directory, in the nav, and in the source code, run:

```sh
docs/util/check-links.sh
```

The script needs [lychee](https://lychee.cli.rs) and `jq`. To check only the in-product links (the pages passed to `useDocsUrl` and `getDocsUrl`), run:

```sh
bun run lint-docs-links
```

CI runs both checks.

## Preview docs as you write them

You'll need [Bun](https://bun.sh) and a checkout of the private `metabase-dot-com` repo at `~/metabase-dot-com`. Then run:

```
./bin/mage docs-preview
```

Your browser opens `http://localhost:4000/docs/latest/`, and your edits show up as you save them. Only `/docs/latest/` pages work.

To preview a worktree or another checkout, pass its path. If `metabase-dot-com` is somewhere else, pass `--site DIR` or set `METABASE_DOT_COM_DIR`.

## Regenerate docs built from source

Some docs pages are generated from the source code. A scheduled GitHub workflow regenerates them every weekday and opens a PR with any changes.

To regenerate them yourself, first install the [prerequisites for building Metabase](./build.md#install-the-prerequisites): Java, the Clojure CLI, Node.js, and Bun. You don't need to install Babashka, since `./bin/mage` installs it for you. Then install the frontend dependencies:

```
bun install
```

Then run:

```
./bin/mage docs-generate
```

To regenerate one group of pages, pass its suite name. For example:

```
./bin/mage docs-generate backend
```

To list the suites, run `./bin/mage docs-generate -h`. If any suite fails, the last line of output lists it.

## Updating API docs

To update an API endpoint description, you'll need to edit the comment in the [source code for that endpoint](https://github.com/metabase/metabase/tree/master/src/metabase/api).

To bring your changes into `docs/latest/api-documentation`, you'll need to open a separate PR. Check out a new branch from the current release branch, and run:

```
clojure -M:ee:doc api-documentation
```

## Images

Save the image as a PNG (or a GIF for animations), usually in the `images` folder next to the page, and link to it with a relative path, like `![Dashboard filters](./images/dashboard-filters.png)`.

When you push to a PR that isn't a draft (or mark a draft ready for review), a bot uploads the image to `cdn.metabase.com`, points the link at the CDN with the image's size (`?w=<width>&h=<height>`), deletes the file from your branch, and commits. Pull before you push again. The bot fails if no page links to an image you added.

For an image with light and dark versions, add the dark one with `#gh-dark-mode-only` at the end of the link and mark the light one with `#gh-light-mode-only`, like `![Dashboard filters](./images/dashboard-filters-dark.png#gh-dark-mode-only)`. The bot turns them into linked images so GitHub shows the one that matches the reader's theme. An image without a suffix shows in both themes.

To replace an image that's already on the CDN, add the new file and change the link back to its local path.

The bot can't upload images from a fork. Ask a maintainer to push your branch to metabase/metabase and open a new PR from it.

## Style guide

Follow the [Metabase writing style guide](https://github.com/metabase/metabase/blob/master/.claude/skills/_shared/metabase-style-guide.md) and its [mechanics](https://github.com/metabase/metabase/blob/master/.claude/skills/_shared/metabase-style-mechanics.md), and the [`metabase-docs` skill](https://github.com/metabase/metabase/blob/master/.claude/skills/metabase-docs/SKILL.md) for the rules that only the docs need.
