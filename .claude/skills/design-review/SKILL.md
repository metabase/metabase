---
name: design-review
description: Review a user-facing change from a product design standpoint, the way a product designer would review a PR. Checks consistency with neighboring pages, visual economy (repeated indicators, needless lines, alignment, weight), how tables and text fit (truncation, row height, text size), empty and loading states, what the user sees after each action, modals and dialogs, forms and settings, placement of actions, choice of control, data display, and the structure of UI copy. Use when reviewing a pull request, branch, or diff that changes what users see, or when asked for a design review of a screen.
allowed-tools: Read, Grep, Bash, Glob, Skill
metadata:
  metareview:
    title: Design review
    kind: agent
    rule: User-facing frontend files changed
    watches: ["*.tsx", "*.jsx", "*.css"]
    icon: palette
    color: pink
---

# Design Review Skill

Review what the user will see and do, not how the code is written. Each principle below is a mistake that passes
lint, type-check and code review, because every part it uses is valid on its own.

## Scope

Out of scope, because other checks own them:

- Color tokens, `metabase/ui` components, and spacing values. Which token a gap uses is out of scope; whether text
  is cut off, crowded or out of scale with its neighbors is in scope.
- How a shared component looks in its own states (hover, selected, focus). That is the component's concern.
- Accessibility, performance and code quality: the [`typescript-review`](../typescript-review/SKILL.md) skill.
- Tone, personality, brand voice, and wording that is too technical for its reader. Neither flag a playful line nor
  defend one.

Review what the change adds or edits. Report a fault in untouched code on the same screen once, under "Outside this
change", only when the change makes it worse or copies it.

Judge a screen by the amount of content it is expected to hold. An unusually large list, name or count is an edge
case, and a design is not a finding for serving the usual case better than the edge case.

## Procedure

1. **Find the screens.** List each screen and region the change renders. When the change is one of a stack of PRs,
   review the screen at the top of the stack; if only a fragment is visible, say so in the report.
2. **Look at each screenshot before you read the code of its screen.** The code tells you what was meant, and
   after reading it you will see the screenshot as the author did. For each screenshot, write down what is wrong
   with it as a picture, before you know why:
   - text cut off with an ellipsis, and what was lost;
   - text that is smaller, larger or lighter than its neighbors in the same role;
   - lines of text crowded against an edge or against each other, or spaced too far apart;
   - text that belongs to no control and no section;
   - two fills that are nearly the same;
   - a region that always reads the same, whatever the item;
   - a component that looks borrowed from another kind of view.

   Each entry becomes a finding under a principle below, or one sentence under "needs a designer". Carry the list
   to the report: an entry you noted here and then dropped needs a reason.
3. **Classify each screen** as generic, bespoke or unlisted ([Kinds of screen](#kinds-of-screen)). This decides
   which principles apply.
4. **List the states of each screen.** Nothing exists yet, a search matched nothing, loading, error, long content,
   and each condition that blocks the user (permission, a setting turned off, read-only). Find what renders in each.
5. **Walk each action.** For each action the change adds (a click, a submit, a task that runs in the background),
   trace its handlers and say what the user sees next: when it succeeds, when it fails, when it finishes after the
   user has closed its modal, and when it leaves nothing to do. Most design faults in a new flow are here, not in
   any one state.
6. **Name the level of each control.** For each control the change adds: does it belong to the page, a list, a
   card, a sidebar or a row, and what does it act on?
7. **List what each screen draws.** For each region, from a screenshot or from the layout code, list every line,
   divider, icon, badge, count and label. For each one, name what it tells the user that nothing else in the view
   does. Then compare the controls that sit side by side, and look along each row for things out of line. The
   [Visual economy](#visual-economy) principles depend on this list; a review that skips it finds faults of flow
   and wording only.
8. **Apply the principles from the diff.** Each one has a "From the diff" check.
9. **Look at the rendered screen when an instance is already running.** Do not start one. Drive it with the
   [`playwright-mcp-metabase`](../playwright-mcp-metabase/SKILL.md) skill, or read screenshots attached to the PR.
   Visit every state from step 4, in light and dark mode, and perform every action from step 5. Screenshots show
   states and not what follows an action. Each principle with a "Rendered" check needs this step; without it,
   report those principles as not checked.
10. **Report** ([Report](#report)).

A list built by hand from stacked rows, in place of the section's table component, usually produces several findings
at once: no columns, values out of line, an empty state made of a fake row. Check for it early.

## Kinds of screen

| Kind | Screens | Principles |
|---|---|---|
| Generic | `/admin`, `/monitor`, `/data-studio`, collection pages | All |
| Bespoke | Notebook editor, question view (`/question`), SQL editor, metric explorer, AI exploration page, documents, dashboards (viewing and editing), home page | Those not marked **Generic**, unless the principle says otherwise |
| Unlisted | Any other screen | All, but report a principle marked **Generic** as a question |

Generic pages are built from shared page, section, list and form patterns. Bespoke screens are designed one at a
time, and deliberately break some of those patterns.

## Principles

A principle marked **Generic** applies in full only to generic pages. Severity is "should fix" unless the principle
says otherwise.

### Consistency

#### Same role, same control, within a section (Generic)

A control that does the same job as a control on sibling pages uses the same component and the same variant. A
valid component is not enough. The unit is the nav section: another section may use a different pattern. Page-level
tabs are one role, whatever they switch.

- **From the diff:** For each pattern the change adds or edits (tabs, filters, page header, table, card, empty
  state), find the sibling pages in the same nav section and compare the component and variant they use.
- **Rendered:** Open each nav item of the section in turn and compare the same region.
- **Exception:** A control at a different level. `Tabs variant="pills"` is right as a toggle inside a card or a
  sidebar, and a finding as page-level tabs where sibling pages use `PillTabNavigation`.
- **Exception:** [Patterns not to copy](#patterns-not-to-copy).
- **Exception:** A list expected to hold fewer than about a dozen items may be a grid of cards where sibling pages
  use tables, and may sit in a narrower column.
- **Not a finding:** A pattern the change sets out to replace. When the stated purpose of the PR is to move a screen
  from one pattern to another, do not report the new pattern as a departure from its neighbors.
- **Not a finding:** Failures shown as an `Alert` in a form and as inline text elsewhere in the same feature.

When a change adds a shared component for a pattern, or edits a page that still has an older form of it, the older
form is a finding.

#### A list of like items is a list, not a table of attributes

The attributes table, a column of field names beside a column of values, is for the fields of one thing: "Client
ID", "Registered", "Last used". A list of items of one kind (the users of a client, the events of its activity)
uses a list component, such as the "Broken dependents" list in the detail pane of
`/monitor/dependency-diagnostics/broken`.

- **From the diff:** A label-and-value component whose labels come from data, such as a user's name or an event's
  type, and not from a fixed set of field names.
- **Rendered:** Read down the left column. Names of fields are right; names of people or events are a list.

#### Rows of a name and a value line up in columns

Rows that each pair a name with a value, such as request headers or query parameters, put the names in one column
and the values in another: a table with "Name", "Value" and, where rows have one, "Source" columns. A value that
starts wherever its name ends leaves a ragged edge, and a name can run into its value ("Authorization Bearer …").

- **From the diff:** Rows that render a name and its value inline, one after the other, with no fixed width or
  column for the name.
- **Rendered:** Look down the start of the values. They share a left edge.

### Surfaces

#### A card or filter has a different fill from what it sits on (Generic)

A bordered card whose fill is the secondary background, on a page that is also the secondary background, looks
transparent. On the secondary background, a card or filter is the primary background (white in light mode).

- **From the diff:** For each container added or restyled, walk up to the layout component, find the fill of the
  surface under it, and compare the two tokens. A hand-styled `div` with a border and radius in place of `Card` is
  the usual cause.
- **Rendered:** For each bordered region, check that the inside differs from the outside, in light and dark mode.
- **Question, not a finding:** a container with a border and no fill of its own, on the secondary background. Some
  containers sit on the page on purpose.
- **Not a finding:** A white card with a border on a white page. The rule is about the secondary background only.
- **Not a finding:** A panel whose fill is a different shade from the page under it, with or without a border. The
  rule is about two fills that are the same token.
- **Bespoke screens:** report as a question. In the notebook editor, a bordered button takes the tint of the block
  it sits in, on purpose.

#### Two fills side by side match or clearly differ

Severity: nit. Two gray regions on one screen whose fills are nearly the same, such as an `Alert` above a stack of
gray cards, look like a mistake. Use the same token for both, or a fill that is plainly different.

- **From the diff:** Two containers on one screen with different background tokens from the same family of light
  grays. An `Alert` variant placed on a page of filled cards is the usual case.
- **Rendered:** Look for two neighboring regions whose fills differ by a shade.

### Visual economy

Everything a screen draws costs the user attention. These principles apply to every kind of screen.

#### One fact is shown once in a view

A status or a kind is shown by at most one visual indicator and one piece of text: a colored dot beside "Slack app
is working", a red ✕ beside the word "Failed". A picture alone is not always understood, and text alone does not
always catch the eye. Anything beyond that pair repeats it: a row tint, a bold name, a second badge, a count
elsewhere in the view. Keep the pair nearest the thing it describes and cut the rest. An icon in its own color is
one indicator.

When a list and the details of its selected item are on screen together, the details do not repeat what the
selected row shows. A "Changed" badge beside the item's title is a finding when the row has a status icon and the
diff below shows the change.

Two sections of one panel do not state the same fact. "Revoked", its date and the person who revoked are a finding
when they are rows of "Details" and again the newest event of "Activity" below it: give each fact one place.

- **From the diff:** For each status or kind the change renders, list every element that shows it for one item:
  icon, badge, color and text, in the row and in the details beside it. More than one visual indicator, or more
  than one piece of text, is a finding.
- **Rendered:** Cover each indicator in turn. If the view says the same without it, it should go.
- **Not a finding:** A details page reached by navigation that restates the status its list showed.
- **Not a finding:** A logo or an icon with the name of what it stands for beside it: a database engine's logo and
  "PostgreSQL". Not every user knows the logo.
- **Not a finding:** A form field in error that shows it several ways: a red border, a red label and a message that
  explains the error.
- **Not a finding:** The rows of a list that each carry the icon of their kind, under a heading that already names
  the kind: the same icon on every row of "Headers". It says what kind of thing a row is and adds visual interest.

#### A value that never varies is not shown

A row, a well or a badge that reads the same for every item tells the user nothing. A "Body" section with a well
that only ever says "JSON" is a finding: remove the well, and let the section's description say it once if it
needs saying.

- **From the diff:** A region whose content is a literal string or a constant, not a field of the item, in a view
  that otherwise shows the item's fields.
- **Rendered:** Ask whether the region could read differently for another item. If not, it should go.
- **Not a finding:** A heading, a label or a description.

#### A line marks a structure that is really there

A guide line down the side of nested rows is for a tree with more than one level. With one level, the indent
already shows the nesting. A divider separates groups that nothing else separates: groups with their own headings
or spacing need none.

- **From the diff:** Each `Divider`, and each border drawn between groups or down the side of nested rows. For a
  guide line, find how deep the data can nest. For a divider, check whether a heading or a gap already separates
  the groups.
- **Rendered:** Cover the line. If the grouping reads the same without it, it is a finding.
- **Not a finding:** The lines a shared table or list component draws between its rows.

#### Things in a row line up

Severity: nit. An icon is centred on the first line of the text beside it. Text and controls in one row share a
baseline or a centre line. Values stacked in one card share a left edge: a value in a code style whose padding
pushes it a few pixels right of the plain value above it is a finding.

- **From the diff:** An icon and text in a row that is aligned to the top or nudged with a margin, where the icon
  and the line of text differ in height.
- **Rendered:** Look along each row that holds an icon and text.

#### Weight follows importance

Report as a question. A control or a note that the user rarely needs takes little space and draws little
attention. A control that changes only how content is laid out (side by side or inline, grid or list) is a pair of
icon buttons with tooltips, not a labeled control. A hint about a field sits on the field's line or under it, not in
a block of its own.

- **From the diff:** A `SegmentedControl` with text labels whose value changes layout only. A hint rendered as its
  own row or box beside the control it explains.
- **Rendered:** Name the three things that draw the eye first, and check that they are the three that matter most
  for the task.

#### Content the user reads together is shown together

Report as a question. Tabs are for views the user takes one at a time. Two short blocks about the same item that
the user reads together, such as a summary of a change and the change itself, are stacked on one surface. Two forms
of the same content are a different case: see
[Two views of one thing are tabs, not a switch](#two-views-of-one-thing-are-tabs-not-a-switch).

- **From the diff:** Tabs inside a details pane where each tab holds a short block about the same item and neither
  is another form of the other.

#### A familiar kind of view follows its best-known form

A code diff, a file tree, a calendar, a chat thread: users learned these in other products. Follow the conventions
of the product they know the view from, and do not invent a new look for it.

For a code diff that product is GitHub. Each removed or added line is a full-width red or green row that starts
with a minus or plus sign, the changed words within a line have a stronger tint, and nothing is underlined.

- **From the diff:** For a diff view, the styles of changed lines and words: `text-decoration`, colored text with no
  row background, no plus or minus signs.
- **Rendered:** Compare the view with the same kind of content in the reference product.

### States

#### An empty list shows an empty state in place of the list (Generic)

When a list or table holds nothing, its column headings go too, and no placeholder row stands in for the content.
The controls above the list (search, create menu) stay. "Nothing exists yet" and "your search matched nothing" are
separate states with separate text.

- **From the diff:** Find what renders when the data is empty. A placeholder item pushed into the data, or a table
  rendered with zero rows, is a finding. A placeholder rendered through the list's row component also gets the
  row's hover state and does nothing when clicked: report that as its own finding, under
  [Nothing looks clickable that is not](#nothing-looks-clickable-that-is-not).
- **Rendered:** Open the list with no items, and with a search that matches nothing.
- **Exception:** `/data-studio/library` only, which shows a placeholder row per empty section because it lists
  several entity types in one table. No other page copies this.
- **Does not apply:** A modal the user has emptied by acting in it. That modal closes; see
  [Flow and feedback](#flow-and-feedback).

#### An empty state says what the thing is and gives the next step (Generic)

The shape is icon, heading, one or two lines of helper text, primary button. An illustration may replace the icon.
The button is the action that fills the list, and a missing button is a finding unless there is a reason it cannot
or should not be there.

The empty state's button is the page's one primary action in that state, because the eye goes to the empty state.
A create control in the page header is not a filled button while the list is empty.

When the user cannot take the action, the text says why and the button leads to whatever unblocks it. When nothing
the user can do unblocks it, there is no button. There is also no button when the list fills from outside the app
and the user has no action to take here, as with a list of apps connected to their account.

An empty state that is only a heading ("No active clients") is a finding, including on a list that fills from
outside the app. It needs a line that says what the list holds and how items come to appear in it.

- **From the diff:** List each condition that makes the create action unavailable and check that the empty state
  has a branch for it. An empty state that says nothing exists ("No actions yet") to a user who lacks permission to
  see what exists is a finding. Read the props of each empty state the change renders: a title with no message is a
  finding.
- **Rendered:** Open the empty list as an admin, as a non-admin, and with the prerequisite turned off. Read the
  empty state as someone who has never seen the page: does it say what will appear here, and how?

#### Loading is a skeleton, not a spinner

For a page, a side panel or a list, on every kind of screen. Spinners are overused across the app, so sibling pages
that show one are not a reason to add another. Report a sibling page's spinner under "Outside this change".

- **From the diff:** `Loader`, `LoadingAndErrorWrapper` or another spinner as the loading branch of a page, panel
  or list.
- **Exception:** A small element inside a page, such as a single button.
- **Exception:** The query builders, where no skeleton fits what will load.

#### Search and filter cover the whole list

- **A list of things people make** (snippets, actions, collections): load it all, virtualize the rows, and search
  and filter in the browser. Pagination is a finding.
- **A log with no upper bound** (task runs, sessions, API key activity): pagination is acceptable when search,
  filter and sort run on the server across every page.
- **In both:** a search or filter that covers only the rows already loaded is a finding.

- **From the diff:** Page-number state or a pagination control on a new list. A search or filter applied in the
  browser to one page of a paginated response.

### Modals and dialogs

A dialog confirms. A modal holds one task, such as creating an entity or picking an item from a location.

#### A modal has one task and one primary action

A secondary action is common, and a tertiary one is sometimes right.

A modal that edits settings commits them with a primary button and has "Cancel" beside it. Its controls do not each
save as they change.

What the modal lets the user do follows from its task. In a modal for reviewing suggestions about a field, the
field's details are there to help the decision, so they are read-only: editing the field there is a second task.

- **From the diff:** Count the `variant="filled"` buttons inside each modal. List what the user can change in the
  modal, and check that each belongs to the modal's task. A modal with no button, whose controls each send a request
  on change.

#### A confirmation dialog asks a question, and its button answers with the same verb

The title is a question: "Delete this item?". The primary button repeats the title's verb: "Delete". The secondary
button is "Cancel".

- **From the diff:** A title with no question mark. A confirm button of "Yes", "OK" or "Confirm". A cancel button
  of "No". A confirm button whose verb differs from the title's.

#### A modal's title is a command

"Create a new dashboard". The primary button need not repeat it; "Save" is fine.

- **From the diff:** A modal `title` that is a noun phrase, including on a modal that holds settings and creates
  nothing.

#### A task too big for a modal is a page

A modal holds one small task. A modal built as a workspace is a finding: a list with the details of its selected
item beside it, tabs, its own search or filters, or a dialog that opens from inside it. Make it a page, with the
modal's primary action as the page's.

A modal or dialog that only runs long, and scrolls, should probably be a page: report it as a question.

- **From the diff:** A modal at its largest size or full screen. A modal holding two panes, tabs, a long form,
  several sections, or a list of unbounded length. A second modal or dialog opened from a control inside it.
- **Rendered:** Open each modal at a normal window height with realistic content.

#### Details go in a drawer

A drawer (docked modal) shows the details of an item selected in the main content, or more information about the
entity being viewed.

- **From the diff:** A centered modal used to show a row's details.

#### A destructive action is either undoable or confirmed

Destructive means delete, remove, discard, reset or turn off.

- **Undo is possible and the blast radius is small:** act at once, with no dialog, and offer undo. Archiving and
  moving to the trash are of this kind.
- **Otherwise:** a confirmation dialog first, whose primary button is the theme's error color.

- **From the diff:** A handler that destroys something, called straight from a click, with no undo offered. A
  confirmation dialog in front of an undoable action on one item. A destructive confirm button that is not the
  error color.
- **Not a finding:** A setting changed to another value, or to none, which the user can set back by hand. This
  holds with or without an undo on its toast, and when sibling settings offer one.

### Flow and feedback

#### A missing prerequisite is a prompt with a way forward, not an error

When the user cannot proceed because something is not set up (no AI provider, a setting turned off, a feature not
enabled), say what is needed and link to where to set it up. Use the notice the app already has for that
prerequisite, such as `AIProviderConfigurationNotice` for a missing AI provider. Error styling is for something
that failed.

- **From the diff:** An `Alert color="error"` or red text whose message says something is not configured, disabled
  or unavailable. Search the app for an existing notice for the same prerequisite.

#### When a step finishes, the user sees the next step

A task the user is waiting on moves to its result when it completes. It does not return to its starting form, and
does not stop at a screen whose only content is a button to continue.

A flow can be finished from wherever it can be started. When a task has two entry points (a database's panel and a
table's panel), each one leads on to the later steps.

- **From the diff:** For each task that runs in the background, find what renders when it completes while its modal
  or panel is still open. For each entry point to a flow, check that the flow's later steps are reachable from it.
- **Exception:** A task the user is expected to repeat may return to its start.
- **Not a finding:** A task that cannot be started again while its results wait for review. "Review suggestions"
  replaces "Generate field metadata" until the user applies or discards the pending suggestions.

#### No modal opens unless the user did something to open it

A blocking modal in front of the user is the result of their own action. A task that finishes after the user closed
or minimized its modal reports through the page (a changed button, a badge, a toast), and does not open a modal.

- **From the diff:** A call that opens a modal from an effect, from a polling callback, or from the success handler
  of another modal's action.
- **Not a finding:** "Minimize" in place of the close button on a modal that shows a background task in progress.
  It tells the user that leaving the modal does not cancel the task.

#### Finishing or abandoning a task closes its modal

When the last item is handled, or the task is discarded, the modal closes. It does not stay open with nothing in
it.

- **From the diff:** An empty or "nothing left" branch in a modal's body that the user reaches by acting in that
  modal. Do not ask for a better empty state there; ask for the modal to close.
- **Exception:** A completion screen that confirms the flow is done, where a summary of what happened helps the
  user.

#### Success is a toast; a failure is shown where it happened

Confirmation that an action worked is a toast, not a banner in the page or modal.

A failure or a form error is generally not a toast. Its message is specific and sits next to the thing that failed,
so that the user can see where the problem is and what to fix. Several failures are listed one by one, each on the
row it belongs to. A section that failed to load looks like a failure, not like a normal card of content. A request
that fails ends the loading state: the page shows the error and a way to retry, not a skeleton that never resolves.

- **From the diff:** A success message rendered in the page or modal with a dismiss button. An error toast for a
  failure that belongs to a field, a row or a section on screen, or one with a generic message.
- **Exception:** A control that is its own feedback, such as a "Test connection" button that starts the test, shows
  its progress, and shows pass or fail.
- **Exception:** An error toast as a last resort: for an unexpected server or application failure, or for a failure
  the user can do nothing about from this screen. A failure that can be expected of the action and that the user can
  act on (a revoke to retry, a value to correct, a test that does not go through) is not one: it is shown on the
  item the user acted on.
- **Exception:** An error toast for a button that stands alone, outside any form, row or card, so that no place
  beside it can hold the message: "Recompute" in a section header. A modal is acceptable when the failure is
  critical.
- **Not a finding:** The error toast on a setting that saves as soon as the user picks a value. The pick was valid,
  so the failure is the server's and the user can correct nothing. Where the server rejects a pick the screen
  offered (an archived segment), the finding is the offered choice, under
  [The user cannot make an invalid choice](#the-user-cannot-make-an-invalid-choice), and the toast stands.

#### A slow action shows that it is under way, on its button

When an action takes time to complete, its button stays where it is and shows the pending state: the label changes
("Canceling…") and a small spinner sits at the left of the label.

A button that has a pending state also has a failed state: the failure is described beside, above or below it.

An item that is being acted on says so in words. A card that only fades while its database is deleted does not;
it needs a label such as "Deleting…".

An action that cannot run says so. It does not do nothing when clicked, and its button does not disappear without
a reason given. A button that is disabled while something else runs (every other card's "Revoke access" during one
revoke) says why.

- **From the diff:** A button that is removed, or only disabled, while its request is pending. A button with a
  pending state whose failure is reported somewhere else. A confirmation dialog that closes as soon as its button is
  clicked, before the request returns. A handler with a branch that returns without telling the user. A `loading`
  button that hides its label in place of changing it is a nit.
- **Not a finding:** A disabled button with no tooltip, when the screen makes the reason plain: "Download" while
  the filters match no logs. A tooltip there over-explains.

#### An action does not throw away what the user typed

Text the user has typed and not yet submitted survives every other action on the screen. Reverting one item in a
modal does not clear the commit message typed in that modal; a refetch, a tab switch or a failed submit does not
empty a form. A choice of view the user made, such as how a list is grouped, survives in the same way.

- **From the diff:** For each text input or form, find what resets its state: a remount on refetch or on a changed
  `key`, a loading branch that replaces the form, a reset in another action's success handler. Follow each action on
  the screen and check whether the typed value is still there afterwards.
- **Not a finding:** Input cleared by the action that submits it, or by the user's own cancel or discard.

### Forms and settings

#### A settings page follows the shared settings patterns (Generic)

`/admin/settings/git-sync` is the reference for everything here except the three items in
[Patterns not to copy](#patterns-not-to-copy). These are guidelines: report a departure, and accept a reason.

- **Title:** The page has an h1 title. A description is optional and goes below the title.
- **Sections:** Settings are grouped into sections, each with a title at the default h2 size, as on
  `/admin/settings/general`. A section holds related settings; a section with no title, or with unrelated things in
  it, is a finding.
- **Fields:** A field has a label above it, a description only where the label is not enough, and a placeholder that
  shows an example value.
- **Dependent fields:** A field that depends on another choice appears only when that choice makes it relevant.
- **Switches:** A switch has a label that names the setting or says what turning it on does ("Let people chat with
  Metabot"), and nothing else beside it.
- **One-off actions:** An action such as "Pull changes now" or "Turn off git integration" is not a form field. It
  is a row: title, description, button on the right. These rows sit below the settings, the destructive one last.
- **Advanced:** A collapsed "Advanced" section for rarely changed settings is allowed, not required.

Saving follows one of two patterns:

- **Save changes:** when the whole page configures one thing (a database, an integration) and changing it would be
  destructive. The button goes at the bottom right.
- **Immediate:** otherwise a setting may take effect as soon as it changes, with no save button.

- **From the diff:** A `SettingsSection` with no `title`, or with `SETTINGS_CARD_TITLE_PROPS` or a `size` override
  in `titleProps`. A hand-styled bold `Text` standing in for a section title.
- **Not a finding:** Saved values shown read-only for reference, such as an integration's connection details, even
  when the only way to change one is to clear them all.

#### A field's helper text is the field's own description

On every kind of screen, including a filter popover. Text that explains a field is passed to the field's
`description` prop. A separate `Text` placed under the field takes whatever size and line spacing it is given, and
ends up looser or larger than the helper text of every other field.

- **From the diff:** A `Text` rendered directly after an input or a `Select` that explains that field, above all
  one with its own `lh`, `size` or margin.
- **Rendered:** Compare the helper text with the helper text of another field in the app. Lines spaced further
  apart than body text are a finding.

### Controls

#### Nothing looks clickable that is not

A hover state, a pointer cursor or row styling promises an action.

- **From the diff:** Static content rendered through an interactive component (a row, a button, a link) with no
  handler. A pointer cursor on an element that only shows a tooltip or a hover card.
- **Rendered:** Hover and click every element that reacts to the pointer.
- **Not a finding:** Items that can be clicked and items that cannot look alike at rest, when only the clickable
  ones react to hover.

#### The control fits the kind of choice

Picking one of a set uses a control that shows the current choice. A button is for doing something.

- **Four options or fewer:** a Radio group or a SegmentedControl, with the options in the open. Use a Radio group
  when the options are long or need explaining, and a SegmentedControl when they are short and clear on their own.
  An option may have a description.
- **More than four, or a list that comes from data:** a Select.
- **A Select for four or fewer is right when** space is tight, or the choices should not sit in the open on that
  screen.

- **From the diff:** A button whose handler opens a list of options and stores the pick, whether the list opens in a
  menu, a popover or a modal: "Change suite". A Select over two or three fixed options where there is room to show
  them. The wrong control is a finding of its own, apart from any finding about where the control sits.

#### The user cannot make an invalid choice

An option the user may not pick is left out of the list, or disabled with the reason in helper text or shown on
hover. A control does not accept a choice and then report it as an error.

A stored choice that has since become invalid is not the user's error. Show it as a warning that says what to do
next.

- **From the diff:** A validation message or a rejected request for a value that the control offered. An error
  state on a control whose cause is one of its own options.

#### A control shows the value that is in effect

A control that reads as empty while a stored value still applies misleads: "No default segment" while an archived
segment is still added to new questions.

- **From the diff:** A stored value that the control cannot show (archived, deleted, no longer offered) and that
  falls back to the empty option. Find out whether the stored value still takes effect.
- **Not a finding:** The stored value no longer takes effect, so the empty reading is true.
- **Question:** The change does not show whether the stored value takes effect.

#### A page has at most one primary action in any one state (Generic)

One filled button on screen at a time; the rest are default or subtle. A page may show a different primary action
in each state. A second filled button is a finding, and the author may give a reason.

The filled button is for an action users come to the page to do. A one-time or cosmetic step, such as downloading
an app icon during setup, takes a default button, even when no other filled button is on screen.

- **From the diff:** Two `variant="filled"` buttons whose conditions allow both to render together. A filled button
  on a step the user does once, or that changes only how something looks.
- **Rendered:** Count the filled buttons in each state.
- **Exception:** A filled button in a modal or drawer open over the page counts for the modal.
- **Not a finding:** A filled button for the one thing users commonly do on a page they otherwise only read:
  "Download" on a logs page, where reading is passive and filtering supports it.

#### The primary action is first or last in a group of buttons

Never in the middle. Icon buttons and a close button count as members of the group.

- **From the diff:** A filled button with a sibling button on each side.

#### Two views of one thing are tabs, not a switch

A switch is a setting that is on or off. Moving between two views of the same content (current and proposed, before
and after) uses tabs or a SegmentedControl that names each view, and opens on the view the user came for.

- **From the diff:** A `Switch` whose handler changes which data the surface shows and saves nothing.

#### A view opens in its simplest useful form

Where a view has modes, it opens in the one that is simplest and serves most people. A diff opens inline, not side
by side. Report as a question unless a convention settles the answer, as it does for a diff.

- **From the diff:** The initial value of each piece of state behind a mode control.

#### Controls side by side share one form

Actions of the same rank in one group use the same component and variant, and their icons are on the same side of
their labels. "Open" as a link with its icon after the text, beside "Revert" as a subtle button with its icon
before the text, is a finding. A primary action differs from its neighbors by its variant and by nothing else.

- **From the diff:** For sibling `Button`, `Anchor` and `ActionIcon` elements in one group, compare the component,
  `variant`, `size`, and `leftSection` against `rightSection`.

#### A button has no external-link icon

Severity: nit. A control that does something is a button, and stays one when the doing happens in another
application. The external-link icon is for links that take the user somewhere.

- **From the diff:** `Button` with an `external` icon in `leftSection` or `rightSection`.

### Placement

#### An action sits at the level of the thing it acts on (Generic)

- **The entity being viewed, or the page's list:** top right of the page, whether or not the list has a search bar.
  Where a search bar spans the top of the list, the action goes to its right.
- **One row:** in the row, in a column of its own.
- **Whatever changes what the whole page shows** (a picker, a scope selector): above everything it changes, not in a
  side panel beside it.

- **From the diff:** For each button added, name what it acts on and check that it renders in that level's place.
  An entity action inside a side panel or under the content is a finding. So is a control placed by a word in its
  name and not by what it acts on: "Required filter" is a setting of the table, and does not go in the header of
  the table's list of fields. A neighbor in the same place is a precedent only when it acts on the same thing.

#### A row's action has its own column (Generic)

Values of one kind (status, date, count) line up down the list. An action that appears on some rows must not push
those rows' values out of line.

- **From the diff:** A button rendered conditionally inside a cell or beside a value.
- **Rendered:** Run an eye down each column of a list that has a row with an action and a row without.

#### A list has a search bar

A list whose length is set by data has a search bar at its top, whether it is on a page, in a side panel or in a
modal. A list with no small bound, such as the changed items of a sync or the rows of a log, is a finding without
one. Where the expected size is unclear, report a question. A list expected to hold fewer than about a dozen items
does not need one.

- **Not a finding:** In a master-detail layout, a search that covers only the selected item's list. A master-detail
  layout with no search at all, over a list with no small bound, is a finding.

#### Text that explains a page sits in its empty state or an alert (Generic)

A line such as "Revoked clients are kept on record." does not sit bare on the page between the tabs and the
content. What a page is for is said in its empty state. A note the user needs once is a dismissible `Alert`.

- **From the diff:** A `Text` rendered directly in the page layout, outside any section, card or field, above all
  one that appears on one tab only and pushes the content down.
- **Rendered:** Look for a line of text between the page header or tabs and the first control, belonging to
  neither.
- **Not a finding:** The description under a settings page's title, or under a section heading.

### Tables

These apply to every kind of screen. Judge them from a screenshot that shows the usual content. An unusually long
name is an edge case; a date, a URL or a list of scopes is the usual content.

#### A table shows its main columns in full

A column the user came to the table for is not cut off with an ellipsis. When the table already scrolls sideways,
truncating a column saves nothing, and every column shows its full content. A date is never truncated.

A column that holds a list and would run long shows a count ("5 scopes") when a details panel lists the items.

- **From the diff:** `truncate`, `lineClamp`, `text-overflow: ellipsis`, or a fixed or maximum width on a column, in
  a table that has horizontal scroll or whose details panel does not repeat the value.
- **Rendered:** Find each cell that ends in "…". Name what was cut off and whether the user can read it anywhere
  else on the screen.
- **Not a finding:** A secondary column truncated in a table that must fit its container, when the full value is in
  the row's details.

#### A table row is tall enough for its text

A cell with two lines of text has at least 16px of space above the first line and below the second. A row at the
height made for one line crowds them. Make the row taller, or split the cell into two columns.

- **From the diff:** A cell that stacks two `Text` elements (a name over an id) in a table whose row height is the
  default or a fixed value.
- **Rendered:** Compare the gap between a two-line cell's text and the row's borders with the gap in a one-line
  row.

#### Cells of one table share one text size

A value that stands for "nothing" ("Never used", "None", "—") is the same size as the real values in its column and
in the other columns. It may be a lighter color.

- **From the diff:** A `size` or `fz` on the `Text` of one branch of a cell that the other branch, or the other
  columns, do not have.
- **Rendered:** Look down each column for a value smaller or larger than those above and below it.

### Cards

For a card that stands for one item in a list or grid. A table row keeps its action in a column of its own; see
[Placement](#placement).

#### A card's title is the most prominent text on it

The title is read first. Weight alone is not enough: a bold title at the size of the lines under it does not look
like a title.

- **From the diff:** A card title set to the body text size, such as `Title` with `fz="md"`.
- **Rendered:** Glance at the card. The first thing read is its title.
- **Not a finding:** A title one size above the lines under it (14px over 12px) that is also heavier and darker.

#### A card uses at most three text styles

Severity: nit. A style is one combination of size, color and weight. Title, body and secondary are enough; buttons
do not count.

- **From the diff:** Count the distinct combinations of size, `c` and `fw` on the `Text` and `Title` elements of
  the card.

#### Each value on a card says what it is

A value has a label, or its own wording says what kind of fact it is. "Connected December 16, 2026" does. "See your
Metabase content and data structure" does not say that it is a permission the app holds.

- **From the diff:** A field of the item rendered as bare text, with no label and no wording of its own around it.
- **Rendered:** Read each line of the card alone and name what it is.

#### A supporting detail sits under the title or in the top-right corner

A timestamp, or another detail that only supports the card, goes directly below the title or in the card's
top-right corner. It is not one more line further down the stack.

- **From the diff:** A date or status rendered below other lines of the card's content.

#### A card's actions sit along its bottom edge

- **One action:** bottom left, or full width across the bottom.
- **A main action and a supporting one:** the main action at the bottom left with the supporting one to its right,
  or both full width and stacked, the main action above.
- **A large piece of information at the bottom that gives the action its context:** the information at the bottom
  left and the button at the bottom right.

- **From the diff:** A button in the card's header row, or in its top-right corner.

### Data display

#### A chart's colors are named in a legend

Each segment or series has a legend item: a swatch in its color, its value, and what it stands for. Text beside a
chart that is not keyed to the colors is not a legend. Every color has an item and every item has a color.

- **Rendered:** For each color in a chart, find where the screen says what it means.

#### A status icon sits on the thing that has the status

The icon is next to its cause (the failed test, the missing configuration), not on a container that only holds it.
The user can read what it means without opening a tooltip.

- **From the diff:** A status icon whose only explanation is a tooltip. A status icon and a plain entity icon
  sharing one slot across sibling rows.
- **Not a finding:** Secondary text behind a tooltip where space is tight and the user can decide without it, such
  as a column of explanations in a modal. On a full page, report it as a question.
- **Not a finding:** A reference value the user rarely needs, such as a token, shown in a hover card on an info
  icon.

#### An icon means one thing on a screen

One glyph has one meaning within a view. The same glyph as a row's status and as the kind of action on a summary
line, with different meanings, is a finding. The navigation counts as part of the view: an action's page whose title
icon is the glyph the sidebar uses for "Services" reads as a service.

- **From the diff:** Collect each icon `name` the view renders, and what it stands for at each use. Compare each
  with the icons of the section's navigation items.

#### A number is shown only where the amount matters

An indicator that answers yes or no (something failed, something needs attention) is a status icon. A count is for
when the user needs to know how many. One badge does not mean "items in this tab" on one tab and "failures" on
another.

A count of the items in a tab, a group or a list earns its place when the list can grow past what the eye takes in
at a glance, about five items, or when its rows are not on screen. The count then tells the user the scale: none, a
few, more than a hundred. The tabs of Alerts management ("All alerts 126", "Failing 16", "Ownerless 45") are right.

A count of a few rows that the user can already see is a finding: remove it. Examples are "3 items • 2 people"
above a list of three items, and "2 changed" in the header of a group with two rows under it. Summing up the view
in a line of counts is a habit of AI-built UI.

- **From the diff:** For each count passed to a tab, badge, nav item or group header, name the question it answers,
  find how many items the list is expected to hold, and check whether those items are on screen beside the count. A
  button label that can read as a count of zero ("Apply 0 suggestions"). A string built from the lengths of the
  lists rendered beside it.
- **Rendered:** Compare the indicator with the same indicator on sibling tabs.
- **Not a finding:** A count on each of a set of tabs or filters whose lists can run to dozens of items.

### Copy

These are rules of structure. Leave tone to the writers.

#### A heading names the content under it

For a heading that labels a section or a list: "Results summary", "Dependency test coverage", "How to sync with
git". Not a question ("How do you want to sync with git?"), and not a fragment that says what the block does
("Covers what this app is built on"). It uses the product's term for a thing ("dependency"), not a paraphrase
("what this app is built on").

A verb-led label, "X does Y" where a label should say "this is X", is a habit of AI-written copy. Treat it as a
sign that nobody edited the text.

- **From the diff:** A heading, section title or column header that ends in a question mark or has a verb with no
  subject. A paraphrase where the product already has a noun. A group title that names only some of the controls
  under it: "Required filter" over a required field and a default segment that people can remove.
- **Rendered:** Cover the content. If the heading alone does not say what is under it, it is a finding.
- **Nit:** A section title written as an instruction with a full stop: "Create a Slack app and connect to it."
- **Nit:** A heading shaped like a question, with no question mark, that still names its content: "What changed"
  over a list of changes.
- **Exception:** Button and menu labels, helper text, modal titles and confirmation dialog titles.
- **Exception:** A label written to be read together with the options under it: "Generate" over the checkboxes
  "Semantic types", "Data sensitivities" and "Descriptions".

#### A label does not repeat what its context already says

A heading does not restate the page title or the selected tab. Items in a legend or list do not each repeat the
noun: "6 passed", "1 failed" under "Tests summary", not "6 tests passed".

- **From the diff:** Read each new heading with the page title, breadcrumb and tab above it. Read each group of
  sibling labels for a word they all share. A heading whose text is a variable, such as an entity's name, needs
  something beside it that says what kind of entity it is; when the name repeats the page title or tab ("Project
  Linter tests" on the Tests tab of Project Linter), the heading restates its context and should say what the
  content is. Helper text that restates its field's label ("How
  sensitive this data is" under "Data sensitivity") is a nit, even when a sibling field does the same. So is the
  empty option of a select that repeats the field's label ("No required field" under "Required field").
  For a tooltip that repeats text the item already shows, judge the element that carries it. If that element earns
  its place without the tooltip, as a logo does by making the item quick to recognise, the tooltip is a nit: at
  worst slightly redundant, and of some use to a screen reader. If the element exists only to carry the tooltip, as
  an info icon does, it is a finding: with redundant content the icon adds nothing and should go.

#### A label does not say what the control's form already shows

Severity: nit. An accordion reads "Connection details", not "View connection details".

- **From the diff:** "View", "Show", "See", "Click to" or "Expand" opening an accordion label. "Select" or "Choose"
  opening a field label.
- **Exception:** Buttons, whose label is the verb.

#### One thing has one name

A state has the same name in the list, the summary, the legend and the tooltips. "No result" in one place and "not
run" in another is a finding.

An action has one verb, from the text that announces it, through its button, to the message that confirms it. "Accept
the suggestions", "Apply 2 suggestions" and "2 values written" for one action is a finding.

"No value" is a state too. "Empty" in a table column, "Unspecified" and "No semantic type" in the pickers is a
finding.

- **From the diff:** Collect every string the change shows for each status value, every string it shows where a
  value is missing, and every verb it uses for each action. Compare each nav item with the title of the page it
  opens, in every state of that page: "Usage stats" opening a page titled "Usage metrics" is a finding.
- **Nit:** Near-synonyms spread across separate screens, which the user would not take for different acts: "sign
  in", "connect" and "approve" for linking an app.
- **Nit:** A second name that appears only outside the screen the user works in, such as in a generated commit
  message.
- **Question:** Two terms that may name different things: "last push" and "last sync". Ask which is meant.
- **Not a finding:** One name for end users and another for admins: "apps" in account settings, "clients" in the
  admin log.
- **Not a finding:** The short form of a name after its full form has been given. A page titled "Data actions" may
  say "actions" in the rest of its text.

#### A button says what it acts on, unless that is unmistakable

"Remove" alone is a finding when the user cannot tell what will be removed. A button that opens a confirmation uses
the dialog's verb: not "Remove" on the page and "Clear" in the dialog.

- **From the diff:** A one-word destructive label on a button outside the row or card of a single named thing. A
  trigger whose verb differs from its dialog's title.
- **Exception:** A button in a row or dialog whose subject is the object.
- **Not a finding:** A label whose meaning comes from what is on screen. "Cancel" closes a form and stops a run in
  progress, in the same modal. A "Preview" switch for suggestions and a "Preview" button for data may share a panel.

#### Button labels are short, active verbs; helper text is rare

A button that opens a modal, a panel or a set of options is still a verb: "Change order", not "Sorting"; "View sync
options", not "Sync options".

- **From the diff:** A button label of more than three words, or one that is not a verb. Read the label of every
  button the change adds, including one that takes the name of the modal or section it opens ("Required filter").
  A description on most fields of a form, or under most section headings of a page. A control that has a
  description on one screen and none on another.
- **Not a finding:** A description that says what a setting does when its label cannot, such as that a rule applies
  only to new questions.
- **Not a finding:** A row of buttons that collapses to icons with tooltips where the panel is too narrow for the
  labels. This holds when a button the change adds is what makes the row collapse. Do not cite the collapse in
  support of another finding.
- **Not a finding:** An empty state's helper line, or the description on an action row of a settings page.
- **Not a finding:** A button that reads as the status of a running task ("Generating field metadata…") and opens
  that task's progress.

#### A description is a complete sentence

Helper text and section descriptions can be read alone. "How long to wait for the response, up to 30s. Without one,
the service's." ends in a fragment: its last sentence has no verb and leans on the one before for its noun. Write
"If none is set, the service's timeout applies."

- **From the diff:** Read the last sentence of each description the change adds. One that ends in a possessive, or
  has no verb, is a finding.
- **Not a finding:** A first sentence that takes the heading as its subject ("Sent as JSON." under "Body").

#### Sentence case everywhere

Buttons, headings, labels, menu items and tabs. Only proper nouns keep their capitals: "Download app icon".

A label that refers literally to a thing in another product is written as that product writes it: "Client Secret"
for the value Slack's own settings call "Client Secret". This covers only the other product's name for the thing.
The words around it stay in sentence case, and so does a label that merely describes something in that product.

- **From the diff:** A translated string in which a word after the first is capitalized and is neither a proper
  noun nor another product's name for the thing the label points to. A label put in capitals by a style, such as
  `tt="uppercase"` on a section title, is a nit.
  Read the siblings the new label sits beside (the other tabs, the other menu items): one in title case, such as
  "Login History" beside the new "Connected apps", goes under "outside this change".

#### A page title is text (Generic)

Severity: nit. No logo or icon beside it, including on a page about a third-party product.

- **From the diff:** An `Icon` or image inside a page title.
- **Exception:** Collection pages, where the icon shows whether the collection is official or git-synced. Version
  0.67 is planned to change this; remove the exception then.

## Patterns not to copy

These exist in the app and are being removed. A change that adds one is a finding on every kind of screen, even
when its neighbors do the same.

- A spinner as the loading state of a page, a side panel or a list.
- "Enabled" or "Disabled" beside a switch.
- A settings section title shrunk with `SETTINGS_CARD_TITLE_PROPS`.
- A question as a settings section heading.
- A placeholder row standing in for an empty state, outside `/data-studio/library`.

## Report

Order findings by severity, then by screen. For each finding give:

- **Principle:** its heading from this file.
- **Severity:** should fix, nit, or question.
- **Where:** `file:line`, and the screen and region.
- **What the user sees.**
- **Fix:** the concrete change, naming the component or the text.

Rules for the report:

- A question is for a principle that says "report as a question", for a **Generic** principle on an unlisted screen,
  and for a departure the author may have intended.
- Report at most five nits. Past that, give the count and the principle names.
- Report nothing that no principle here covers. When the screen has a problem of layout, density or visual hierarchy
  that these principles do not name, say "needs a designer" and describe what you saw in one sentence. Do not say it
  for a problem that appears only with an unusual amount of content.
- No praise, and no restating of the diff.
- End with what was not checked: the rendered step if it did not run, each state you could not reach, each action
  you traced in the code and did not perform, and each screen you saw only in part.
