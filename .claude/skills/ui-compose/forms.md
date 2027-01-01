# Forms

## Decide how the form saves

| The values | Save | Example |
| --- | --- | --- |
| Independent settings, each safe to change alone | Each control saves when it changes. No Save button | `AdminSettingInput` rows on `/admin/settings/general` |
| Fields that depend on each other, need validation together, or create something | One form with a submit button | `/admin/settings/git-sync`, every create modal |

Don't mix the two in one card. On a page that does both, keep the auto-saving settings and the form in separate cards.

**Auto-save in Admin settings** goes through `AdminSettingInput` or `useAdminSetting` from `metabase/settings`. Selects, radios and switches save on change, text inputs on blur, and the hook toasts `Changes saved` or the error. Don't add your own toast or spinner. Both need a setting key that exists on the backend; without one, build a form.

**Auto-save anywhere else**, like a drawer or a Data Studio detail page:

- **One control** calls its mutation from `onChange`. See `frontend/src/metabase/dashboard/components/DashboardSettingsSidebar/DashboardSettingsSidebar.tsx`.
- **A few fields** go in a `FormProvider` with `FormInlineUpdater` from `metabase/forms` and no submit button. It debounces, saves in order and rolls a failed save back. See `frontend/src/metabase/transforms/pages/TransformSettingsPage/TransformSettingsSection/UpdateIncrementalSettings.tsx`.
- **Toast the failure**, and the success only when the screen doesn't already show the saved value. One toast per save.

## Build forms with `metabase/forms`

`metabase/forms` wraps Formik and Yup around the `metabase/ui` inputs. The exports are in `frontend/src/metabase/forms/components/index.ts`: `FormProvider`, `Form`, `FormTextInput`, `FormTextarea`, `FormNumberInput`, `FormSelect`, `FormMultiSelect`, `FormSwitch`, `FormCheckbox`, `FormRadioGroup`, `FormSegmentedControl`, `FormDateInput`, `FormSubmitButton`, `FormErrorMessage` and more.

```tsx
<FormProvider
  initialValues={initialValues}
  validationSchema={validationSchema}
  onSubmit={handleSubmit}
>
  {({ dirty }) => (
    <Form>
      <Stack gap="lg">
        <FormTextInput name="name" label={t`Name`} required />
        <FormSelect name="group_id" label={t`Group`} data={groupOptions} required />
        <FormTextarea name="description" label={t`Description`} />
        <Group justify="flex-end" gap="sm">
          <FormErrorMessage />
          <FormSubmitButton label={t`Save changes`} variant="filled" disabled={!dirty} />
        </Group>
      </Stack>
    </Form>
  )}
</FormProvider>
```

- **`onSubmit` awaits the mutation** with `.unwrap()`, so a failure reaches `FormErrorMessage` and the button's failed state.
- **Don't hold form values in component state or Redux**, and don't write your own `onChange` plumbing for a field `metabase/forms` has.
- **A control `metabase/forms` lacks** gets a small wrapper that uses Formik's `useField`, like the wrappers in `frontend/src/metabase/forms/components/`.

## Fields

- **Every field has a `label`**, in sentence case, with no colon. A placeholder is never the label.
- **Help goes in `description`**, one sentence, under the label. Longer help is a docs link.
- **A placeholder is an example value** (`ldap.yourdomain.org`), or nothing.
- **Required fields take `required`**, which adds the asterisk. Optional fields are unmarked. Don't write "(optional)".
- **Order**: the fields everything else depends on first, then required, then optional. Advanced options go in a collapsed section.
- **One column.** Put two fields side by side only when they're one value in two parts, like a host and a port.
- **Space fields with `Stack gap="lg"`** in a card, and `gap="xl"` in a `density="relaxed"` modal. Don't put a `mb` on each field.
- **Width**: fields fill the form's column. Cap the form, not the fields. A value with a known short length, like a port, can be narrower.
- **Defaults**: fill in the value most people want. A form that works when submitted untouched is the goal.
- **Choosing the control**: see "Choose between similar inputs" in [components.md](./components.md).
- **An on or off setting that stands alone** is a bold label and a description, with a `Switch` under them that reads `Enabled` or `Disabled`. `AdminSettingInput inputType="boolean"` renders this. In a form, see `ProtectMainBranchSwitch` in `enterprise/frontend/src/metabase-enterprise/remote_sync/components/SettingsForm/`.
- **An on or off setting that other settings depend on** is a `SwitchSettingsSection`: the switch sits in the card's header, and the dependent fields are the card's children, shown only while it's on. It isn't a form field. In a form, read and set the value with Formik's `useField` and pass it as `checked` and `onChange`.
- **A radio group** is `FormRadioGroup` with a `label` and a `description`, and its `Radio`s in a `Stack gap="sm" mt="xxs"`. Stack them; don't lay them out in a row.
- **A time of day**: there's no `FormTimeInput`. Pick by what the person is setting, and say which timezone applies in the `description`.

  | The value | Control |
  | --- | --- |
  | How often and when something runs | `Schedule` from `metabase/common/components/Schedule` |
  | Only the hour something runs | A `FormSelect` of hours |
  | An exact time | `TimeInput` from `metabase/ui`, set with `setFieldValue`, as in `frontend/src/metabase/timelines/common/components/EventForm/EventForm.tsx` |
- **A secret** is a `PasswordInput`. **A value to copy**, like a key or a URL, is a `TextInput` with `readOnly` and `variant="read-only"`, plus a `CopyButton`.

## Validation and errors

- **Validate with a Yup schema** passed as `validationSchema`. The messages are in `metabase/utils/errors`: `Yup.string().required(Errors.required).max(100, Errors.maxLength)`.
- **Field errors show under the field** after it's touched. The form components do this.
- **The submit error shows in `FormErrorMessage`**, beside the submit button. Don't also toast it.
- **Don't disable submit for an invalid form** without saying why. Disable it only when nothing has changed (`disabled={!dirty}`), and let validation explain the rest.
- **Errors say how to fix the value.** See [copy.md](./copy.md).

## Buttons

`FormSubmitButton` shows its own loading, success and failure states. Give it `variant="filled"` and a `label`.

| Where the form is | Buttons |
| --- | --- |
| A modal | In `Modal.Footer`: `FormErrorMessage flex={1}`, then Cancel, then the submit button, far right |
| A settings page | Bottom right, under the last card: `FormErrorMessage`, then the submit button. No Cancel. Disabled until something changes |
| A Data Studio create or edit page | `PaneHeaderActions` in the page header: Cancel, then Save. They appear once something changes |
| A drawer | Bottom right of the drawer, Cancel then the submit button. See "A form in a drawer" below |
| A main-app account page | Left-aligned under the fields, no Cancel |

- **The label is the action**: `Create`, `Save changes`, `Set up git integration`. Not `Submit` or `OK`.
- **A destructive action that shares a form's footer**, like archiving in an edit modal, comes before Cancel, so the submit button stays last. See `frontend/src/metabase/timelines/common/components/TimelineForm/TimelineForm.tsx`.
- **A page form that can lose work** adds `<LeaveRouteConfirmModal isEnabled={dirty && !isSubmitting} />` from `metabase/common/components/LeaveConfirmModal`.
- **After a successful submit**: a modal closes, a create page goes to the new item, and a settings page stays put and toasts once.

## A form in a drawer

Decide the same way as on a page, and don't mix the two in one drawer.

- **Fields that are safe to change alone**, like a schedule, a description or a switch, save as they change. There are no buttons.
- **Fields that are saved together** are a form with Cancel and a submit button, shown once something changes.
  - In a `Sidesheet`, the buttons go in `footer`, which stays pinned under the scrolling body. Pass `confirmClose` while the form is dirty.
  - In a docked panel, they go under the form, right-aligned. See `FormButtons` in `frontend/src/metabase/admin/performance/components/StrategyForm.tsx`.
- **Stepping to the previous or next row with unsaved changes** asks first, the same as closing.

## Where a form goes

- **Up to about six fields, creating or editing one thing**: a modal.
- **Editing an item from a list**: the drawer, when the form is short. See [screens.md](./screens.md).
- **Many fields, sections, or anything with an editor**: a page.
- **One value**: edit it inline. `EditableText` from `metabase/common/components/EditableText` does this for names and descriptions.

## Reference forms

- `frontend/src/metabase/admin/settings/components/ApiKeys/CreateApiKeyModal.tsx`: a create modal.
- `enterprise/frontend/src/metabase-enterprise/remote_sync/components/SettingsForm/SettingsForm.tsx`: one form laid out both as a settings page and as a modal.
- `frontend/src/metabase/admin/settings/components/SettingsLdapForm.tsx`: a settings page form with a leave guard and fields locked by environment variables.
- `frontend/src/metabase/transforms/components/JobEditor/JobEditor.tsx`: a Data Studio edit page with Save and Cancel in the header.
