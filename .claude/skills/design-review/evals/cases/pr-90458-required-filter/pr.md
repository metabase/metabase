# Admin controls for the required filter and default segment of a table

## Why

An admin can now set a Table's required filter field, its default value and its default segment in the table metadata UI. The settings and `PUT /api/table/:id` come from the base pull request. This one adds the controls.

Closes GDGT-3704

## What changed

- **Shared controls** in `metadata/components/TableRequiredFilterSettings`. The field list leaves out sensitive, retired and inactive fields. The default value is offered only for a field whose effective type is a date or a datetime, and it uses the query builder's relative date picker. Each control saves at once and shows the server's 400 message on failure.
- **Data Studio.** A "Required filter" group in the Details tab, under Attributes. A person who cannot edit the Table sees the rows disabled, as the Attributes rows are.
- **Legacy Admin > Table Metadata.** A "Required filter" button in the Fields header opens a modal with the same controls. Groups with only the "manage table metadata" permission reach this page and not Data Studio. The button is hidden from a person who cannot edit the Table, as Sorting is. With the button, the Fields header needs about 1440px with a field open. Below that, Sorting, Required filter and Sync options all show as icons with tooltips. The responsiveness e2e test now uses 1440px for its "labels fit" steps.
- The default value and the default segment toasts have Undo. The required field toast has none, because each change of the field moves `required_filter_set_at` and Undo cannot move it back.
- When the stored field is sensitive, retired or inactive, the rule is off. The field control then shows the field's name with its state and the error "<name> is <state>, so this rule is off". An inactive field is not in `table.fields`, so the page fetches it by id.

## Screenshots

Local build that merges #90462 and #90458. `Orders` requires a filter on `Created At`, with the default "Previous 30 days" and the default segment "Not deleted".

**Data Studio**

<table>
<tr><td valign="top">No rule.<br><img width="420" alt="Data Studio, no rule" src="https://github.com/user-attachments/assets/2740f09f-4a99-49fb-9848-8382103c83a9" /></td><td valign="top">A field that is not a date has no default value.<br><img width="420" alt="Data Studio, Quantity picked" src="https://github.com/user-attachments/assets/2a1f47c2-8844-4cac-b32f-d32fbcbd3620" /></td></tr>
<tr><td valign="top">Default value picker.<br><img width="420" alt="Data Studio, relative date picker" src="https://github.com/user-attachments/assets/b5aed4b6-e8de-46a5-ac17-c984ab1402c0" /></td><td valign="top">Complete rule.<br><img width="420" alt="Data Studio, complete rule" src="https://github.com/user-attachments/assets/88a75755-105a-4b10-bdbc-8f55a61f4217" /></td></tr>
<tr><td valign="top">Only the required field toast has no Undo.<br><img width="420" alt="Toasts for the required field and the default value" src="https://github.com/user-attachments/assets/0c2a8d53-95cc-4960-b688-34233b0e1ca3" /></td><td valign="top">A person who cannot edit the Table (<code>can_write</code> set to false in the response).<br><img width="420" alt="Data Studio, disabled rows" src="https://github.com/user-attachments/assets/4490e9c1-8f80-4805-aba0-1499090b71f4" /></td></tr>
<tr><td valign="top">The field is sensitive, so the rule is off.<br><img width="420" alt="Data Studio, rule off" src="https://github.com/user-attachments/assets/3d7c7532-4cc5-4c0c-b7b2-65339f2fa1df" /></td><td></td></tr>
</table>

**Legacy Table Metadata**

<table>
<tr><td valign="top">Button, 1440px wide.<br><img width="420" alt="Fields header with labels" src="https://github.com/user-attachments/assets/71be9463-21f6-47c1-9151-2112e3296525" /></td><td valign="top">Button, 1280px wide with a field open.<br><img width="420" alt="Fields header with icons" src="https://github.com/user-attachments/assets/6238cc09-83fe-44d1-9120-a062a6ac30ca" /></td></tr>
<tr><td valign="top">No rule.<br><img width="420" alt="Modal, no rule" src="https://github.com/user-attachments/assets/433deba9-b03e-41b1-a7a5-d478376a3abe" /></td><td valign="top">Complete rule.<br><img width="420" alt="Modal, complete rule" src="https://github.com/user-attachments/assets/52fcb5e8-4910-4f05-b94c-08de22126f42" /></td></tr>
<tr><td valign="top">The field is sensitive, so the rule is off.<br><img width="420" alt="Modal, rule off" src="https://github.com/user-attachments/assets/14add996-dd03-4586-8837-8fbd4461c825" /></td><td></td></tr>
</table>

## Known gaps

- Undo on the default segment sends the previous value. While the stored segment is archived, the API returns `null`, so Undo after picking another segment clears the archived one.
- A stored default whose unit the picker does not offer (`second`, `millisecond`) shows as "No default value". Only a direct API call can store one.

## Tests

- Unit tests for the shared controls: the options, the request body of each control, Undo, the rule-off states, a server error and the stacked layout. The page specs check that the controls render, and what a person who cannot edit sees.
- Checked in a running app (OSS, admin) on both pages. Set `Created At`, "Previous 30 days" and "Not deleted" on Orders, and confirmed them in `GET /api/table/2`. Picked a field that is not a date, cleared the default, used Undo, cleared the field (the server cleared the default and the time and kept the segment), marked the field sensitive, and picked an archived segment (the 400 message showed).

- Checked on a local build that merges this branch with #90462: a new question on `Orders` starts with the filter and the segment, and an unfiltered query runs after the rule is cleared.

## Merge order

Draft. It merges last, after the stage 3 pull requests. Do not merge before them.



