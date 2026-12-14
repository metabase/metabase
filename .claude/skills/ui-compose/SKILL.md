---
name: ui-compose
description: Build or change a Metabase feature screen (a list page, settings page, detail page, drawer, form or modal) when there is no Figma spec. Use before writing the UI for a new or reworked screen in Data Studio, Monitor, the Embedding Hub, Admin or the main app, including prompts like "build a settings page" or "add a page that lists X". Covers which `metabase/ui` components and page shells to reuse, layout and spacing, type hierarchy, density, empty, loading and error states, overlay choice, forms, tables and UI copy.
---

# Compose a Metabase feature screen

A screen passes design review when it looks like the screens next to it. Build it from the parts those screens use, and copy the nearest one before you invent anything.

This skill covers how a screen looks and reads. Also load **typescript-write** for the code itself. Paths are relative to this skill's directory unless they start with `frontend/`, `enterprise/` or `docs/`.

## Work in this order

1. **Find the space and the pattern.** Most new pages go in Data Studio, Monitor, the Embedding Hub or Admin, and most are one of two patterns. Each space supplies a different shell, and a page built with another space's wrapper gets doubled padding or the wrong heading scale.

   | Pattern | What it is | Where | Copy this screen |
   | --- | --- | --- | --- |
   | List page | A search input with a Filter button or a primary action beside it, over a list of one type of thing. A row opens a drawer (a panel docked beside the list, or a `Sidesheet` over it) or a detail page | Data Studio, Monitor, Embedding Hub, some of Admin | `/monitor/notifications` (drawer), `/data-studio/transforms` (detail page), `/admin/performance/dashboards-and-questions` (drawer, in Admin) |
   | Settings page | A page title over cards of settings, saved one by one or with one Save button | Admin settings, Embedding Hub | `/admin/settings/git-sync` |

   [screens.md](./screens.md) maps those URLs to files, and has the anatomy of each pattern, a skeleton for each space, and where to register a route and a nav item. A new page in the main app is rare; screens.md covers that last.

2. **Read the reference screen and one sibling page** in the same nav section before you write anything. Match the sibling when it and this skill disagree about something small, and say so in your summary.

3. **Pick components before you write markup.** Look in this order, and stop at the first hit: `metabase/ui`, then `metabase/common/components`, then the space's own kit. See [components.md](./components.md).

4. **Lay the page out from the shell inward**: page header, then the toolbar or sections, then the controls. See [layout.md](./layout.md).

5. **Build every state, not only the one with data**: first load, refetch, empty, no search results, error, no permission, and a paid feature that's off. See [states.md](./states.md).

6. **Write the copy last, as a pass over the whole screen.** See [copy.md](./copy.md).

7. **Check your work** with the list at the end of this file.

## Rules that hold on every screen

- **Every element comes from `metabase/ui`.** No `@mantine/core` imports, and no raw `div`, `h2`, `p`, `button`, `input` or `table` where a component exists.
- **Style with Mantine style props.** Use a CSS module for what props can't express, like a pseudo-class, a grid template or a border on one side. No `sx`, and no inline `style` for spacing or color.
- **Colors are semantic tokens**, through `c`, `bg` and `bd`, or `var(--mb-color-*)` in a CSS module. No hex, `rgb()`, named colors, `color-mix()` or `--mb-base-color-*`. The keys are in `frontend/src/metabase/ui/colors/types/color-keys.ts`. If no key fits, stop and ask; don't approximate.
- **Spacing, radius and shadow are scale keys** (`gap="lg"`, not `gap={16}`). The scales are in `frontend/src/metabase/ui/theme.ts`. A raw `rem` value is only for a width, height or max-width.
- **At most one `variant="filled"` button per view.** Everything else is `default` or `subtle`. Destructive actions add `color="negative"`.
- **Every user-facing string goes through `ttag`**, in sentence case.
- **Don't change `metabase/ui` to make a screen work**, and don't add a new shared component for one screen. If the screen needs something the design system lacks, build it in the feature folder from layout primitives and tokens, and flag it. A real design-system change belongs to **metabase-ui-component-from-figma**.

## Which reference to read

Read [screens.md](./screens.md) and [components.md](./components.md) every time. Read the rest when the screen needs them.

- [components.md](./components.md): where to search, and which component replaces which hand-rolled element.
- [screens.md](./screens.md): the list page and the settings page, the drawer, and what each space supplies.
- [layout.md](./layout.md): spacing rhythm, type hierarchy, color roles, density, widths.
- [tables.md](./tables.md): `TreeTable`, columns, row actions, selection, pagination.
- [forms.md](./forms.md): `metabase/forms`, auto-save or a Save button, button placement, validation.
- [states.md](./states.md): empty, loading and error states.
- [overlays.md](./overlays.md): modal, popover, drawer, side sheet, menu, tooltip or toast.
- [copy.md](./copy.md): titles, buttons, confirmations, empty states, toasts.

## Related skills and docs

- **typescript-write**: types, tests and the checks to run. Its shared `react-redux-patterns.md` covers RTK Query and the async branches the states in this skill render.
- **metabase-ui-component-from-figma**: restyling or adding a `metabase/ui` component from a Figma spec. If a ticket has a Figma spec for the screen, the spec decides the layout, and this skill still decides which components and tokens to use.
- **fe-modularization**: which module the new screen's files belong in.
- **analytics-events**: tracking clicks and views on the new screen.
- **playwright-mcp-metabase**: looking at the finished screen in a browser.
- `frontend/AGENTS.md`: enterprise-only UI goes through the plugin system.
- `../_shared/metabase-style-guide.md`: the voice the UI copy shares with the docs.

## Check before you finish

- [ ] The page uses its space's wrapper, and adds no padding or max-width the shell already sets.
- [ ] A list page has one toolbar row, one list of one type of thing, and rows that open a drawer or a detail page.
- [ ] Every import is from `metabase/ui`, `metabase/common/components`, `metabase/forms` or the space's kit. Nothing is hand-rolled that [components.md](./components.md) lists.
- [ ] No color literal, no `color-mix`, no off-scale spacing. `bun run lint-oxlint-pure` passes (it runs `metabase/no-color-literals`, `metabase/valid-theme-tokens` and `metabase/no-literal-metabase-strings`), and stylelint passes on any CSS module you added.
- [ ] One `Title order={1}` at most, and heading levels don't skip.
- [ ] At most one filled button per view. Destructive actions ask for confirmation.
- [ ] Loading, empty and error states exist for every region that loads data.
- [ ] Icon-only buttons have an `aria-label`. Every input has a label.
- [ ] All strings are tagged, in sentence case, and follow [copy.md](./copy.md).
- [ ] The screen reads correctly in light and dark themes. Semantic tokens do this for you; a literal doesn't.
- [ ] `bun run type-check-pure` passes.

In your summary, name the reference screen you copied and list each design decision the references didn't answer, so a designer can check those first.
