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

### Links to Metabase docs and Learn

Every in-product link to `metabase.com/docs` or `metabase.com/learn` needs UTM parameters, so we can tell which
link people clicked.

- Build the URL with `useDocsUrl` or `useLearnUrl` from `metabase/common/hooks`, or with the `getDocsUrl` or
  `getLearnUrl` selectors from `metabase/selectors/settings`. Don't hardcode it.
- Always pass `utm` with both `utm_campaign` and `utm_content`. The helpers fill in `utm_source` and `utm_medium`,
  and the docs helpers also add `source_plan`.
- `utm_campaign` is the feature area, like `permissions` or `models`. Reuse an existing campaign if one fits.
- `utm_content` is the place the link appears, like `browse_models-empty`. Search for the value before you use it:
  two links in different places must not share the same campaign and content.

```ts
const { url, showMetabaseLinks } = useDocsUrl("permissions/data", {
  utm: { utm_campaign: "permissions", utm_content: "impersonation_modal" },
});
```

### Enterprise Features

Enterprise functionality MUST use the plugin system. It is very important to not expose enterprise code in the OSS version.

### Scripts

@../.claude/skills/_shared/typescript-commands.md
