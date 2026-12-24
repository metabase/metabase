# @metabase/ui

Metabase's React components, theme, colors, and icons, built on Mantine. Intended for Metabase's own products. Other uses aren't supported.

[Source](https://github.com/metabase/metabase/tree/master/frontend/src/metabase/ui) · [Changelog](https://github.com/metabase/metabase/blob/master/frontend/ui-package/CHANGELOG.md)

## Installation

Requires a React 19.2 or later application. Choose your package manager:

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

### Icons

If you know which icon you need, import it directly to avoid loading the full icon registry. The icon is an SVG component, so use `width` and `height` to size it. Here the text already labels the button, so the icon is decorative:

```tsx
import TableIcon from "@metabase/ui/icons/table";

export function ViewTableButton({ onClick }: { onClick: () => void }) {
  return (
    <button onClick={onClick} type="button">
      <TableIcon width={16} height={16} aria-hidden="true" /> View table
    </button>
  );
}
```

If the icon name is only known at runtime, use the name-based `Icon` component instead.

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
| `react`, `react-dom`                                | `^19.2.0`         |
| `dayjs`                                             | `^1.11.18`        |
| `@mantine/core`, `@mantine/hooks`, `@mantine/dates` | `~9.9.1`          |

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

1. Run [UI Package Version Bump PR](https://github.com/metabase/metabase/actions/workflows/ui-package-version-bump-pr.yml) from `master`. Select the bump and enter a changelog note. To draft it, compare the last stable UI release with `master` (use the verified release commit if the tag is missing). An agent can summarize the consumer-facing changes and any migration steps for review.
2. Review the generated version and changelog PR. In `0.x`, a patch must be compatible. Breaking changes and Mantine upgrades need at least a minor bump.
3. Merge the PR with its `ui-release-trigger` label. **Release UI Package** smoke-tests the tarball, publishes it to npm, and tags the merge commit. No second dispatch is needed.

If the bump workflow pushes a branch but cannot open the PR, open a PR from that branch to `master` and add `ui-release-trigger` rather than dispatching the bump again.

Manual **Release UI Package** dispatches still support dry runs or publishing a version already committed on `master`. Stable versions publish to `latest`. Manually prepared canaries publish to `canary`.

The bump workflow starts from a stable version. If `master` is on a canary, open a PR to `master` that sets `frontend/ui-package/package.json` to the intended unpublished stable version (for example, `0.2.0-canary.1` → `0.2.0`) and adds its entry to `frontend/ui-package/CHANGELOG.md`. Apply `ui-release-trigger` before merging to publish that stable version. Subsequent releases can use the bump workflow again.

Before enabling live publishing, create the GitHub environment `ui-package-release` and restrict deployments to the `master` branch only. In npm, register `metabase/metabase`, workflow `release-ui-package.yml`, and environment `ui-package-release` as the trusted publisher. Enable `npm publish` under **Allowed actions**. Staged publish alone is not enough.

A dry run resolves the version, checks that the `ui-v<version>` tag and the npm version don't exist yet, builds the package, and smoke-tests the packed archive in Chromium. It doesn't prove that npm authentication works, so the first real run can still fail at the publish step.

The tested archive is uploaded as the `metabase-ui-<version>-<sha7>-attempt-<n>` artifact, also on dry runs, and kept for 90 days. A real run builds and tests again, publishes the archive its own smoke job tested, then pushes the `ui-v<version>` tag on the released commit. It doesn't reuse an earlier dry run's archive.

To retry a failed automatic release, use **Re-run failed jobs** on the original run. If npm accepted the tarball but the publish job reported failure, do not retry the publish. Compare `npm view @metabase/ui@<version> dist.integrity` with the SHA-512 integrity of the tested tarball (`sha512-` followed by the base64-encoded digest). Only if they match, and the tag is absent, create the tag on the commit recorded in that run's summary.

### Manual first publish

If the workflow can't publish yet (for example, npm trusted publishing isn't set up), download the artifact from a green dry run on the commit you're releasing, unzip it to get the `.tgz` file, publish that file with `npm publish ./<file>.tgz --access public` without rebuilding (pass `--tag canary` for a canary release or omit `--tag` for a stable release), then push the `ui-v<version>` tag on that commit by hand. Don't run the workflow for that version again.
