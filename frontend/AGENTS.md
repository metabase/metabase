# Working with frontend code

## Where frontend code lives

This is a high-level guide. Use available search tools to discover the current structure. Update the guide if new high-level modules have been added/discovered.

- Main app UI: `frontend/src/metabase`
- Query builder, notebook, and visualization flow: `frontend/src/metabase/query_builder`
- Dashboard runtime and editing: `frontend/src/metabase/dashboard`
- Admin screens: `frontend/src/metabase/admin`
- Shared app components: `frontend/src/metabase/common/components`
- API clients: `frontend/src/metabase/api`
- Query building and data modeling: `frontend/src/metabase-lib`
- Shared TypeScript types: `frontend/src/metabase-types`
- Global and ambient type declarations: `frontend/src/types`
- Embedding SDK OSS code: `frontend/src/embedding-sdk-bundle` and `frontend/src/embedding-sdk-shared`
- Enterprise-only features: `enterprise/frontend/src/metabase-enterprise`
- Enterprise embedding code: `enterprise/frontend/src/embedding`, `enterprise/frontend/src/embedding-sdk-ee`, and `enterprise/frontend/src/embedding-sdk-package`
- Custom visualization enterprise code: `enterprise/frontend/src/custom-viz`
- Jest unit tests: colocated next to the files they test
- Jest test support and mocks: `frontend/test`
- Cypress E2E scenarios: `e2e/test/scenarios`
- Cypress component test scenarios: `e2e/test-component/scenarios`

## Technology Stack

- **Framework**: React 19 with TypeScript
- **State**: Redux Toolkit
- **Styling**: Mantine style props (preferred) > CSS Modules
- **UI**: `metabase/ui` components built with Mantine v9
- **Package manager**: Bun
- **Build**: Rspack (primary), Webpack (legacy)
- **Testing**: Jest + React Testing Library, Cypress

## Coding Standards

@../docs/developers-guide/frontend.md

Read `docs/developers-guide/frontend.md` before frontend work — it's the detailed guide imported above.

### Load skills before relevant edits

Skills apply based on the files being changed, including small or incidental edits. Invoke
each applicable skill by name before the first relevant edit; more than one skill may
apply. Skills hold the authoritative, detailed rules; when they disagree with the guide
above or the notes below, follow the skill.

- Editing any `.ts`, `.tsx`, `.js`, or `.jsx` file, including tests and configuration → **typescript-write**
- Reviewing a TypeScript/React diff → **typescript-review**
- Writing Cypress E2E specs → **e2e-test-create**, **typescript-write**
- Running / debugging Cypress E2E → **e2e-test**
- Adding product analytics events → **analytics-events**
- Restyling / implementing a `metabase/ui` component from a Figma spec → **metabase-ui-component-from-figma**

### Enterprise Features

Enterprise functionality MUST use the plugin system. It is very important to not expose enterprise code in the OSS version.

### Subpath deployments

Metabase can be served under a path, such as `/metabase`. The router (`Link`, `useNavigate`) and the API client
add that basename; nothing else does. A root-relative URL anywhere else leaves the subpath:

- Wrap root-relative URLs in raw `<a href>` or Mantine `Anchor href`, `window.open`, `window.location.href =`
  and `fetch` with `getSubpathSafeUrl` from `metabase/urls`.
- Pass a URL that a person wrote, such as a markdown link, through `getUrlUnderBasename` instead.
- Build an absolute link, such as a copied link, with `getWithSiteUrl`, or as
  `` `${window.location.origin}${getSubpathSafeUrl(path)}` ``. Never use `window.location.origin + path`.
- `window.location.pathname` and `getRouterLocation().pathname` include the basename; `useLocation()`,
  `LOCATION_CHANGE` payloads and `getPendingNavigationPath()` do not. Compare a pathname that includes it only
  after `stripBasename` from `metabase/router`, and never navigate to `window.location.pathname`.
- Test a new link or path comparison with `setupBasename("/metabase")` from `__support__/basename`.

### Scripts

@../.claude/skills/_shared/typescript-commands.md
