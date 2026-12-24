# Modal, popover, drawer, side sheet, menu, tooltip or toast

Choose by what the person is doing, not by how much room you need.

| The person wants to | Use | Not |
| --- | --- | --- |
| Know what an icon-only button does, or read a short hint | `Tooltip` | Anything interactive |
| Read an explanation of a label or a value | `HoverCard` | Anything they must act on |
| Pick one of up to ten fixed actions | `Menu` | Filters, pickers, changing lists |
| Adjust something right next to the trigger: a filter, a small picker, one value | `Popover` | More than a few controls, or several steps |
| Finish one self-contained task before going back: create or edit a few fields, confirm, pick an item | `Modal` | Reference content, long forms, opening a list item |
| Open an item from a list in Monitor, Admin, Data Studio or the Embedding Hub, and keep the list in view | A drawer: a panel docked beside the list, or a `Sidesheet` over it | Creating something new |
| See or edit the info, settings or history of the thing the page is about | `Sidesheet` | Confirmations |
| Work through many fields or sections, or open something with its own editor or tabs | A page | |
| Learn that an action worked or failed | A toast | Anything they need to read twice |

When two fit, pick the lighter one. A filter is a popover, not a modal. Renaming one thing is inline or a popover, not a side sheet.

## Drawer

A drawer shows the row the person clicked in a list. It's either a panel docked to the right of the list, which stays usable beside it, or a `Sidesheet` that slides over the page. Use the form the sibling lists use, and in Data Studio use the `Sidesheet`. Neither is Mantine's `Drawer`, which the app doesn't use.

The anatomy, the components and the reference screens are under "Drawer or detail page" in [screens.md](./screens.md). In short:

- Row click navigates to `<list>/:id`. Close navigates back.
- Previous and next step through the list. A `Menu` holds the other actions.
- Body: `SidebarSection`s, `DetailsTable` and `SidebarCard` from `metabase/common/components/DetailSidebar`.
- Docked, in Monitor: render it through `Sidebar` from `metabase/monitor/components/MonitorLayout/Sidebar`.
- As a `Sidesheet`: see "Side sheet" below.
- A short edit form can live in the drawer. See "A form in a drawer" in [forms.md](./forms.md). Destructive actions confirm in a modal on top of it.

## Modal

Import `Modal` from `metabase/ui`. Read `frontend/src/metabase/ui/components/overlays/Modal/Modal.mdx` first; it has the full guidelines.

```tsx
<Modal title={t`Create a new API key`} opened onClose={onClose} density="relaxed" size="40rem">
  <FormProvider initialValues={initialValues} validationSchema={schema} onSubmit={handleSubmit}>
    <Form>
      <Stack gap="xl">{/* fields */}</Stack>
      <Modal.Footer>
        <FormErrorMessage flex={1} />
        <Button onClick={onClose}>{t`Cancel`}</Button>
        <FormSubmitButton variant="filled" label={t`Create`} />
      </Modal.Footer>
    </Form>
  </FormProvider>
</Modal>
```

- **Pass the heading as `title`, and put the buttons in `Modal.Footer` as the last child.** Don't build a header or a button row yourself.
- **Buttons are right-aligned, with the primary action last.** Cancel comes before it. Two buttons at most.
- **`density`**: leave the default for a confirmation, a message or a single input. Use `density="relaxed"` with `Stack gap="xl"` when the body is a form with several fields.
- **`layout="centered"`** is for a short message with an illustration, not for forms.
- **Size**: leave the default unless the content needs otherwise. The reference modals use `size="30rem"` for a confirmation and `size="40rem"` for a form.
- **Don't set padding or margins on the modal.** Its types reject them.
- **Don't open a modal from a modal.** For a second step, replace the content and pass `onBack`.
- **More than about six fields, or several sections**: it's a page, not a modal.

**Confirmations** use `ConfirmModal` from `metabase/common/components/ConfirmModal`, or the `useConfirmation` hook from `metabase/common/hooks` when you don't want to hold the open state yourself:

```tsx
const { show, modalContent } = useConfirmation();

show({
  title: t`Delete this API key?`,
  message: t`You won't be able to recover it. You'll have to create a new key.`,
  confirmButtonText: t`Delete`,
  onConfirm: handleDelete,
});
```

Confirm anything that destroys data or can't be undone. Don't confirm an action that has an Undo, or one that's easy to reverse. The confirm button is red by default; for a confirmation that isn't destructive, override it with `confirmButtonProps`.

Reference: `frontend/src/metabase/admin/settings/components/ApiKeys/CreateApiKeyModal.tsx` for a form, `frontend/src/metabase/timelines/common/components/TimelineForm/TimelineForm.tsx` for a footer that also has a destructive action.

## Side sheet

Import `Sidesheet` from `metabase/common/components/Sidesheet`. It slides in from the right over the page, with an overlay behind it. Read `frontend/src/metabase/common/components/Sidesheet/Sidesheet.mdx`.

Use it for the thing the whole page is about, like a question's info or a dashboard's settings, and as the drawer for a row in a list.

```tsx
<Sidesheet title={t`Info`} isOpen onClose={onClose}>
  <SidesheetCard title={t`General`}>{/* content */}</SidesheetCard>
  <SidesheetCard title={t`History`}>{/* content */}</SidesheetCard>
</Sidesheet>
```

- **Use it for an entity's info, settings or history**, where the person looks back and forth between the sheet and the page.
- **`size`** is a preset from `xs` to `xl`. Leave the default unless the content is a table or a timeline.
- **An info panel** is one scrolling column of `SidebarSection`s from `metabase/common/components/DetailSidebar`, with a `DetailsTable` for facts.
- **A settings panel** groups controls in `SidesheetCard`s, each with a `title`. A sheet that needs to drill in uses `SidesheetSubPage`.
- **`actions`** are icon buttons beside the close button. **`footer`** is pinned under the scrolling body.
- **Settings that are safe to change alone save as they're made.** Fields that are saved together are a form, with its buttons in `footer` and `confirmClose` while it's dirty. See "A form in a drawer" in [forms.md](./forms.md).
- Don't build your own from `Modal.Root`.

Reference: `frontend/src/metabase/query_builder/components/view/sidebars/QuestionInfoSidebar/QuestionInfoSidebar.tsx` for info, `frontend/src/metabase/dashboard/components/DashboardSettingsSidebar/DashboardSettingsSidebar.tsx` for settings.

## Popover

Import `Popover` from `metabase/ui`.

- **It's anchored to its trigger and closes on an outside click**, so anything in it must be safe to lose. Apply each change as it's made, or keep it to one small step with one button.
- **A list's filters** use `ListFilterPopover` from `metabase/common/components/ListFilterPopover`, which supplies the Filter button and the Clear filters and Apply footer. Don't build that popover again.
- **Lay out the dropdown with a `Stack`** and scale-key padding. Let the content set the width, with a `miw` if it needs one.
- **Use `position="bottom-start"` or `"bottom-end"`** to line it up with the trigger's edge.
- Reference: `frontend/src/metabase/collections/components/CollectionContent/CollectionTypeFilter.tsx`, for the layout of a hand-built dropdown. It's a list filter that predates `ListFilterPopover`; a new list's filter uses `ListFilterPopover`, in the main app too.

## Menu

Import `Menu` from `metabase/ui`. Read `frontend/src/metabase/ui/components/overlays/Menu/Menu.mdx`.

```tsx
<Menu position="bottom-end">
  <Menu.Target>
    <ActionIcon variant="subtle" aria-label={t`API key actions`}>
      <Icon name="ellipsis" />
    </ActionIcon>
  </Menu.Target>
  <Menu.Dropdown>
    <Menu.Item leftSection={<Icon name="pencil" />} onClick={onEdit}>{t`Edit`}</Menu.Item>
    <Menu.Item leftSection={<Icon name="trash" />} onClick={onDelete}>{t`Delete`}</Menu.Item>
  </Menu.Dropdown>
</Menu>
```

- **Up to ten static actions**, each a verb in sentence case, with an icon when its neighbors have one.
- **Order**: common actions first, destructive ones last. Some menus color the destructive item with `c="feedback-negative"` and some don't; match the sibling screen.
- **A row or a card has one ellipsis menu**, not a row of icon buttons. One frequent action can sit beside it as an `ActionIcon`.
- **The trigger has an `aria-label` and no `Tooltip`.** The menu that opens says what it does, and a tooltip would sit on top of it.
- **A menu in a table row** must keep its clicks from the row. See "Row actions" in [tables.md](./tables.md).

## Tooltip and hover card

- **`Tooltip`** takes a short text `label`. A disabled control gets one that says why.
- **An `ActionIcon` gets one when its icon could be misread**, like Run, Refresh or Duplicate, with the same text as its `aria-label`. Leave it off an ellipsis menu trigger, Close, and previous and next, where the `aria-label` is enough.
- **`HoverCard`** holds a sentence or two that explains a label, a column or a value. Cap its width. Nothing in it should need a click.
- Don't put anything a person needs in order to finish the task in either one. People on a keyboard or a touch screen may never see it.
- Reference: `frontend/src/metabase/common/components/LabelWithInfo/LabelWithInfo.tsx`.

## Toast

```tsx
const [sendToast] = useToast(); // from "metabase/common/hooks"

sendToast({ message: t`API key deleted` });
sendToast({ message: getErrorMessage(error, t`Couldn't delete the API key`), variant: "negative" });
```

- **Confirm an action whose result isn't already visible.** If the row appears in the list, or the modal closes onto the changed page, the screen already said it.
- **Report a failed action** that has no form to show the error in, with `variant: "negative"`.
- **Offer Undo** when the action can be reversed: pass `action`, and an `actionLabel` if "Undo" isn't the right word.
- One toast per action. The options are the `Undo` type in `frontend/src/metabase/redux/store/undo.ts`.
- `useToast` dispatches `addUndo`. Some reference screens dispatch `addUndo` themselves; use the hook in new code.
- Admin settings that auto-save already toast "Changes saved" through `useAdminSetting`. Don't add a second one.
