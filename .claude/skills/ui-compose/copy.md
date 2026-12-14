# UI copy

UI text shares its voice with the docs: plain, short, friendly without being peppy. Read `../_shared/metabase-style-guide.md` for the voice and for Metabase's names for things. This file covers what's specific to a screen.

## Mechanics

- **Tag every string** with `ttag`: `t` for strings, `jt` when the string contains JSX, `ngettext(msgid`...`, `...`, count)` for plurals. Add context with `c("...")` when a translator couldn't tell what a short string or a placeholder refers to. Translate whole phrases; don't glue fragments together. See the "Localization" section of `docs/developers-guide/frontend.md`.
- **Don't write "Metabase" in a string.** Instances can be whitelabeled. Use `getApplicationName` from `metabase/selectors/whitelabel`. Lint enforces this (`metabase/no-literal-metabase-strings`).
- **Build links to Metabase's docs with `useDocsUrl`** from `metabase/common/hooks`, and render them only when it returns `showMetabaseLinks`, as `frontend/src/metabase/browse/metrics/BrowseMetrics.tsx` does. Lint enforces this too.

## Rules for every string

- **Sentence case everywhere**: titles, buttons, tabs, menu items, labels, column headers. `Create an API key`, not `Create an API Key`. Only proper nouns and acronyms keep their capitals.
- **No period on a fragment**: titles, buttons, labels, placeholders, toasts, column headers, empty-state titles. Full sentences, like descriptions and modal bodies, end with a period.
- **No exclamation points, no "successfully", no "please", no "simply".**
- **Use contractions**: `can't`, `won't`, `you'll`.
- **Say "people", or name the role**, not "users", unless you mean a user account.
- **Name the thing the same way everywhere on the screen.** If the title says "API keys", the button doesn't say "token".
- **Don't explain the UI.** `Search...`, not `Type here to search the list below`.
- **An ellipsis** ends a search placeholder. Match the character the sibling screen uses.

## By element

| Element | Rule | Examples from the app |
| --- | --- | --- |
| Page title | A noun phrase naming what's on the page | `API keys`, `Git integration`, `Alerts management` |
| Page description | One sentence: what this is for, or what changing it does | `Keep your content in sync with a git repository.` |
| Card title | What the card holds or decides. A question is fine when the card is one choice | `Server settings`, `How do you want to sync with git?` |
| Field label | A noun phrase. No colon, no "Enter" | `Key name`, `LDAP host` |
| Field description | What the value does, or where to find it | `The key will have the same permissions that the group does.` |
| Placeholder | An example value, or a hint for a free-text field | `ldap.yourdomain.org`, `Something to help you remember what this is for` |
| Setting with a switch | The label names the thing that's on or off, not "Enable" plus the thing. On a settings page the switch itself reads `Enabled` or `Disabled` | `Protect the main branch` |
| Button | A verb, or verb and noun. The primary button of a modal repeats the verb in its title | `Create`, `Save changes`, `Set up git integration` |
| List primary action | `New` with an `add` icon in Data Studio. Elsewhere, verb and noun | `New`, `Create an API key` |
| Secondary button | `Cancel`. Use something else only when "Cancel" is ambiguous | `Cancel`, `Not now` |
| Menu item | A verb, or verb and noun | `Edit`, `Copy link to clipboard`, `Delete alert` |
| Tab | One or two nouns | `Transforms`, `Jobs`, `Runs` |
| Column header | One or two words | `Last checked`, `Channel` |
| Tooltip on an icon button | The action, same as its `aria-label` | `Create a new model`, `Close` |

## Confirmations

- **The title is a question that names the thing**: `Delete this alert?`, `Delete 3 alerts?`, `Archive "Weekly revenue"?`
- **The body says what happens next**, in one or two sentences, and whether it can be undone: `Recipients will stop receiving this alert.` `This can't be undone.`
- **The confirm button repeats the verb**: `Delete`, `Archive`, `Disable link`. Never `Yes` or `OK`.
- **The other button is `Cancel`.**
- Skip the body when the title says it all.

## Empty states

| Situation | Pattern | Example |
| --- | --- | --- |
| Nothing exists yet | `No <things> yet` | `No API keys yet`, `No jobs yet` |
| Nothing matched the search or filters | `No <things> found`, or `No results` | `No jobs found` |
| Nothing exists, and it isn't obvious what to do | Add one sentence that says what the thing is for and how to add one | `Create a measure to define a reusable aggregation for this table.` |
| A first-run page | A title that says what the feature does for the person, then a sentence, then one action | |

Don't apologize, and don't blame the person ("You haven't created any...").

## Toasts

- **Success is a short fragment in the past tense**, thing first or verb first, matching the sibling screen: `Measure created`, `Deleted 1 alert`, `Link copied to clipboard`.
- **Failure says what didn't happen**: `Couldn't delete the alert`. Show the server's message when there is one, with `getErrorMessage(error, fallback)`.
- **Use `ngettext` for counts.**
- No period, no "successfully".

## Errors

- **Say what's wrong and how to fix it**, in the person's terms: `Enter a URL that starts with https://`, not `Invalid input`.
- **Field validation** uses the shared messages in `metabase/utils/errors`, which are short lowercase fragments like `required`.
- **Don't show codes, stack traces or raw exception text** as the only message.
- **A permission problem** says so plainly: `Sorry, you don’t have permission to see that.`
- **Destructive consequences get an `Alert`**, not bold text in a paragraph.

## Before you finish

Read every string on the screen in order, top to bottom, as someone who's never seen the feature. Cut any word that isn't doing work, and fix any pair of strings that name the same thing differently.
