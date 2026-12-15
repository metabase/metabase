# @metabase/ui

Metabase's React components, theme, colors, and icons, built on Mantine. Intended for Metabase's own products. Other uses aren't supported.

[Source](https://github.com/metabase/metabase/tree/master/frontend/src/metabase/ui) · [Changelog](https://github.com/metabase/metabase/blob/master/frontend/ui-package/CHANGELOG.md)

## Installation

Requires a React 19 application. Choose your package manager:

```sh
# npm
npm install @metabase/ui

# Bun
bun add @metabase/ui
```

npm 7+ and Bun install missing peer dependencies automatically. If your app already uses these packages, check the [supported versions](#compatibility).

## Quick start

Import the styles once in your app's entry point and wrap your app with `MetabaseUIProvider`. This example assumes your HTML has an element with `id="root"`.

```tsx
import "@metabase/ui/styles.css"; // baseline, Mantine core and dates, then Metabase's styles
import "@metabase/ui/fonts.css"; // optional: Lato
import { Button, MetabaseUIProvider } from "@metabase/ui";
import { createRoot } from "react-dom/client";

createRoot(document.getElementById("root")!).render(
  <MetabaseUIProvider colorScheme="dark">
    <Button variant="filled">Save</Button>
  </MetabaseUIProvider>,
);
```

`styles.css` includes the Mantine and Metabase styles. Import `fonts.css` to load Lato, or omit it and set `fontFamily` to a font your app provides.

## Provider

Use one `MetabaseUIProvider` at the root of your app. It supplies the theme, color scheme, font, and overlay setup for modals, tooltips, and popovers.

| Prop          | Type                               | Default                     |
| ------------- | ---------------------------------- | --------------------------- |
| `colorScheme` | `"light"` \| `"dark"`              | `"light"`                   |
| `fontFamily`  | `string` (CSS value)               | `"Lato", Arial, sans-serif` |
| `theme`       | `MetabaseUIProviderProps["theme"]` | none                        |

`theme` extends Metabase's Mantine theme. The provider owns `fontFamily`, `colors`, `fn` and `other.colorScheme`. Use the top-level props for font family and color scheme. The provider raises the default tooltip z-index above a custom `other.popover.zIndex` when needed. An explicit tooltip z-index takes precedence. Other keys, such as `components`, `headings`, `fontFamilyMonospace` and `primaryColor`, can still be overridden. `fonts.css` doesn't include the default monospace font.

### Colors

Color names are the ones in Metabase's theme, such as `core-brand` and `text-primary`:

```tsx
<Text c="core-brand" />
<div style={{ color: color("core-brand") }} /> // import { color } from "@metabase/ui"
<div style={{ color: "var(--mb-color-core-brand)" }} />
```

## Compatibility

| Peer dependency                                     | Supported version |
| --------------------------------------------------- | ----------------- |
| `react`, `react-dom`                                | `^19.0.0`         |
| `dayjs`                                             | `^1.11.18`        |
| `@mantine/core`, `@mantine/hooks`, `@mantine/dates` | `~8.3.18`         |

Keep existing dependencies within these ranges. For example, Day.js `1.11.17` needs an update. The Mantine range matches the CSS shipped in `styles.css`.

Declare peers directly if your app imports them or your package manager doesn't install them automatically. TypeScript declarations are included. Importing `@metabase/ui` also loads Metabase's Mantine type augmentation.

For a nonce-based `style-src` Content Security Policy, install `get-nonce` in the host and call `setNonce(nonce)` before mounting the provider. Use the same server-generated nonce as the one in your response policy. Mantine and the modal scroll lock use that shared nonce for their generated style tags.

### Limitations

- You can import the package in Node.js without browser globals. Server-side rendering and hydration are not supported.
- One provider per page.
- The stylesheet and the provider affect the whole page. They set variables on `:root`. The baseline sets `box-sizing` on every element, makes form controls inherit the font, and sets the font and colors on `body`. Mantine sets `data-mantine-color-scheme` on `<html>`.
- The color scheme is controlled only by the `colorScheme` prop. `useColorScheme()` reports it, and its setters do nothing.
- No custom color palette.
- Not tested next to the Metabase embedding SDK.

## License

AGPL-3.0-or-later. See the included `LICENSE.txt` for the full license.

## Build

From the repository root: `bun run build-ui-package` builds `dist/`, and `bun run smoke-ui-package` packs the archive, installs it into a fresh app in a temp directory, builds that app and runs its Playwright tests in Chromium. Flags: `bun run smoke-ui-package -- --no-browser` skips the browser tests, `-- --release-only` runs only the `@release` ones, `-- --with-deps` also installs the system libraries Chromium needs on Linux (this flag uses `sudo` and is set by the release workflow), and `-- --keep` keeps the temp directory. `--with-deps` has no effect with `--no-browser`.

## Releasing

1. Run [UI Package Version Bump PR](https://github.com/metabase/metabase/actions/workflows/ui-package-version-bump-pr.yml) from `master`. Select the bump. In `0.x`, a patch must be compatible. Breaking changes and Mantine upgrades need at least a minor bump.
2. Open the release task list from the Actions run summary. Find the task by run ID and attempt. **Request submitted** means GitHub accepted the request. The task page reports the outcome and links to the PR when one exists.
3. Check the version, changelog and source links in the PR. Edit the changelog if needed. Merge with the `ui-release-trigger` label. **Release UI Package** smoke-tests the tarball, publishes it to npm, and tags the merge commit. No second dispatch is needed.

If no task appears, give the run ID and attempt to the platform owner before retrying. The owner can check webhook delivery and whether the request is waiting for another release task. If preparation failed before opening a PR, resolve the reported problem and rerun the original Actions run. For a stale source, submit a new request from `master`.

If the task links an unfinished draft, check the diff, add any missing labels (`.Team/DevEx` and `ui-release-trigger`) and mark it ready. To abandon it, close it unmerged and submit a new request. A retry of the original run links to its existing PR, even after that PR closes.

Manual **Release UI Package** dispatches still support dry runs or publishing a version already committed on `master`. Stable versions publish to `latest`. Manually prepared canaries publish to `canary`.

The bump workflow starts from a stable version. If `master` is on a canary, open a PR to `master` that sets `frontend/ui-package/package.json` to the intended unpublished stable version (for example, `0.2.0-canary.1` → `0.2.0`) and adds its entry to `frontend/ui-package/CHANGELOG.md`. Apply `ui-release-trigger` before merging to publish that stable version. Subsequent releases can use the bump workflow again.

Before enabling live publishing, create the GitHub environment `ui-package-release` and restrict deployments to the `master` branch only. In npm, register `metabase/metabase`, workflow `release-ui-package.yml`, and environment `ui-package-release` as the trusted publisher. Enable `npm publish` under **Allowed actions**. Staged publish alone is not enough.

A dry run resolves the version, checks that the `ui-v<version>` tag and the npm version don't exist yet, builds the package, and smoke-tests the packed archive in Chromium. It doesn't prove that npm authentication works, so the first real run can still fail at the publish step.

The tested archive is uploaded as the `metabase-ui-<version>-<sha7>-attempt-<n>` artifact, also on dry runs, and kept for 90 days. A real run builds and tests again, publishes the archive its own smoke job tested, then pushes the `ui-v<version>` tag on the released commit. It doesn't reuse an earlier dry run's archive.

To retry a failed automatic release, use **Re-run failed jobs** on the original run. If npm accepted the tarball but the publish job reported failure, do not retry the publish. Compare `npm view @metabase/ui@<version> dist.integrity` with the SHA-512 integrity of the tested tarball (`sha512-` followed by the base64-encoded digest). Only if they match, and the tag is absent, create the tag on the commit recorded in that run's summary.

### Enable release requests

Keep the `UI_RELEASE_TASK_LIST_URL` repository variable unset in production until the platform owner completes rehearsal. Without this variable, the submission workflow fails and tells the maintainer who to contact. Do not substitute another model or a manual note.

1. Import [`task.yaml`](../../bin/ui-package/agents/task.yaml) into a dedicated release namespace named `ui-release`. Use one shared workflow and one enabled trigger. Grant the namespace access to the one configured public repository. Check the GitHub App, repository allowlist and relay grants. Permit pushes only to `agent/**` and check that the task can push only to its own branch in the release flow. Check that the repository default branch is `master` and that both release labels exist.
2. Connect the signed GitHub webhook to the repository's `workflow_run` events. Import [`trigger.yaml`](../../bin/ui-package/agents/trigger.yaml) with the configured GitHub webhook name. Check the exact repository, workflow path, completed action, successful conclusion, manual event, head branch and run title. Verify that the delivery supplies the pinned commit, run ID, attempt, initiating actor and bump.
3. Verify serialization on an isolated installation. The effective trigger limit must be `task_large_sessions_per_namespace=1` in the release namespace, with no other large workloads there. The default limit of four is unsafe. Manual starts use a different limit. Set `task_large_sessions_per_user=0` only on the isolated installation. Try direct UI and API starts with valid copied inputs. Both must fail before creating a task. Verify that only this webhook starts the workflow. Never change shared limits. If the release owner cannot prove these conditions, keep the trigger disabled and leave the repository variable unset.
4. Verify the task can use platform-billed OpenCode with the configured OpenRouter model. Check Node 22.23 or newer, anonymous reads of GitHub runs and PRs, and access to task results for release maintainers. Verify the branch push, draft creation, both labels and the ready transition. Use the rehearsals below to check that only one release advances at a time.
5. After the release owner records all passing checks, repeat the configuration checks for the fixed production target before enabling it. Set `UI_RELEASE_TASK_LIST_URL` to the HTTPS release task list that maintainers can open. To disable new submissions, remove that variable. Disable the trigger too, and inspect in-flight tasks and queued deliveries before enabling it again. Leave existing PRs and reviewer edits in place.

#### Rehearsal

Use a separate public repository with `master` as its default branch. In the rehearsal copies, change the fixed repository in the submission workflow, trigger scope and rule, task repository, GitHub grants, task commands and `release-guard.mjs`. Use a separate namespace, a separate webhook and a separate task-list URL. Set `DEFAULT_RUNNER_KEY` to an available runner in the rehearsal repository. Do not add any input that can select a target. Remove `.github/workflows/release-ui-package.yml` from the rehearsal repository. Give it no npm publishing credentials and deny tag creation.

- Check each bump from `0.1.1` in isolation. Expect `0.1.2`, `0.2.0` and `1.0.0`. Match each result to the repository, run ID, attempt, bump and source commit in the Actions summary. Check the task's link to its PR. Confirm that a missing delivery leaves recovery instructions. Prove that dispatch from another repository, a feature branch, a tag named `master`, and an account without dispatch permission starts no task.
- Start two requests together. Confirm in the event log that one waits at the namespace limit until the first task ends. Repeat with a same-version retry, a fresh request for the same version and a conflicting bump. Check an unlabeled draft and a ready PR with human edits. Each contender must link to the existing PR without changing it. Stop one task after draft creation. Follow the recovery steps and confirm that no second PR exists. Close the original PR and check that rerunning its Actions run links to the closed outcome. Also check that an older request stops after the stable version advances.
- Rehearse a range without consumer changes and a rejected draft. Confirm that neither case edits the package files, pushes a branch or opens a PR. After each outcome, submit a fresh request and verify that admission opens again. Check that an absent, unrelated or inconsistent release tag produces a stop reason.
- For the blind `0.2.0` replay, seed rehearsal `master` at `7ff87b5eb854b2aef9e7620d902106d60b40d562` and retain `ui-v0.1.1`. Add only the release tooling and rehearsal configuration. Keep package files and examples unchanged. In the rehearsal task only, pin the draft evidence command to that historical SHA. Compare its tag and indexed sources with the dispatch SHA before using the draft. They must agree. Keep the dispatch SHA for the guard, file checks and PR base. Do not provide the published changelog or expected results to the model. After the draft, grade the five changes separately: Toast, Node.js imports, style nonces, removal of the direct kbar dependency and removal of the direct Underscore dependency. Check that the nonce instructions say to set it before mounting the provider. Reject server-side rendering claims, unrelated tests and unsupported links. Record this result separately from the local source-selection replay.
- Test merge eligibility offline. Capture the rehearsal PR's `pull_request.closed` payload and its changed paths. Use [the publish workflow](../../.github/workflows/release-ui-package.yml) to check the event, base branch, changed manifest path, merged state, same-repository head and `ui-release-trigger` label. The original rehearsal event must fail the production repository guard. In a copy, map only the rehearsal repository identity to `metabase/metabase` wherever that identity appears. Keep the actual branches, merged state, labels and paths. The complete merged PR must pass the trigger and `determine-release` guard in this copy. Check separate negative copies for an unmerged PR, a different base branch, a fork as the head, a missing label and a changelog-only diff. Do not run the publish workflow.

### Manual first publish

If the workflow can't publish yet (for example, npm trusted publishing isn't set up), download the artifact from a green dry run on the commit you're releasing, unzip it to get the `.tgz` file, publish that file with `npm publish ./<file>.tgz --access public` without rebuilding (pass `--tag canary` for a canary release or omit `--tag` for a stable release), then push the `ui-v<version>` tag on that commit by hand. Don't run the workflow for that version again.
