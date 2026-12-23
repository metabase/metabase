# LLM-generated field metadata and data sensitivity labels [GHY-4379, GHY-4721]

Closes [GHY-4379](https://linear.app/metabase/issue/GHY-4379/create-optional-llm-based-classifier)
Closes [GHY-4721](https://linear.app/metabase/issue/GHY-4721/add-llm-generated-metadata-for-attached-databases)

## Summary

An admin can ask an LLM to suggest field metadata (data sensitivity, semantic type, description) for a database, some schemas or some tables. The suggestions are stored as proposals. Nothing changes until the admin reviews and applies them in Data Studio. This PR includes #84014 (GHY-4721) and replaces the synchronous classify endpoints of the first version of this PR.

## What changes

Backend (EE module `enterprise/data-sensitivity`, premium feature `:data-sensitivity`, superuser only):
- Background runs: `/api/ee/data-sensitivity/runs*` (start, estimate, status, cancel, retry failed tables). A heartbeat and a clustered reaper end the runs of a dead node.
- Proposals: `/api/ee/data-sensitivity/proposals*` (list, apply, reject all). The apply request takes `proposed_values` and `sources`, the proposed value and the source that the reviewer saw per proposal. A proposal whose value changed since, or that is over a human value set since the review read it, is not written and is listed in `failures` as `changed`. Reject all deletes the pending proposals of the visible fields of the visible tables.
- The prompt packet holds metadata, fingerprints, cached field values and a 10-row sample. Hidden tables and retired, sensitive or hidden fields are skipped.
- The call uses the Metabot mini model with structured output, and counts against the Metabot usage limits. Calls log under the new AI usage source "Metadata Generation".
- `GET /api/field/:id` and `GET /api/table/:id/query_metadata` take `preview_ai_proposals`. The EE sandbox `query_metadata` endpoint forwards the parameter too. New `POST /api/field/:id/reset-to-automatic`. `GET /api/field/:id` with `include_editable_data_model`, and the responses of `PUT /api/field/:id` and reset-to-automatic, return `data_sensitivity_source`.

Frontend (`metabase-enterprise/metadata_generation`, Data Studio > Data Model):
- A database pane with a "Generate field metadata" button, and a button per table.
- A generate modal with the AI provider disclosure and the estimate, then run progress with cancel.
- Pending badges, a read-only preview of the suggestions, and a review modal to accept, edit or discard them.
- Source labels on fields: "Set by a person", "Set by AI", "Detected by sync".

## Layer model

Readers see human > AI > deterministic: `metabase_field_user_settings.<col>`, then the new `ai_<col>` columns, then `metabase_field.<col>`. Apply writes the AI layer, or the human layer for a value the admin edited. Sync writes only the deterministic layer.

## Migrations

Version-less changesets in `resources/migrations/2026/`:
- `20261026_field_user_settings_ai_values.yaml`: the `ai_*` columns and `data_sensitivity_set` on `metabase_field_user_settings`.
- `20261026_metadata_generation.yaml`: the tables `metadata_generation_run` and `metadata_generation_proposal`.
- `20261026_ai_analytics_views_metadata_generation_source.yaml`: the analytics views `ai_usage_log` v7 and `metabot_conversations` v9, for the new source.

## How to test

1. On an EE instance with `:data-sensitivity` and Metabot configured, go to Data Studio > Data Model and select a database.
2. Click "Generate field metadata", select one table, and start the run.
3. When the run ends, click "Review suggestions". Accept some suggestions, edit one, and apply.
4. Open a field. Check the value and its source label. Remove your value and check that the AI or sync value shows.
5. On the AI "Usage stats" page, Tokens tab, find the "Metadata Generation" source.

## Screenshots

<details>
<summary>Click to expand</summary>

<img width="450" height="380" alt="01-database-button" src="https://github.com/user-attachments/assets/0da90e06-008e-4e8d-a321-8d43e4abc9cb" />
<img width="450" height="320" alt="02-table-button" src="https://github.com/user-attachments/assets/b7063ccd-5686-4729-91ca-8575ed93b895" />
<img width="620" height="284" alt="03-generate-modal" src="https://github.com/user-attachments/assets/782ac92a-54e1-4ccd-80be-2ff4d9bd9c03" />
<img width="620" height="164" alt="04-run-progress" src="https://github.com/user-attachments/assets/da930dcd-ace1-4c89-8766-74f2c9649e89" />
<img width="850" height="260" alt="05-pending-badge" src="https://github.com/user-attachments/assets/d7196f7a-32b4-4fb0-82c5-76edbf149594" />
<img width="850" height="800" alt="06-ai-preview" src="https://github.com/user-attachments/assets/7e0a2736-6e4a-42db-9cd5-edfa9c74c950" />
<img width="1296" height="766" alt="07-review-modal" src="https://github.com/user-attachments/assets/a19d02a1-0e9c-4f3d-a2b3-9f60d4ed9c4e" />
<img width="1296" height="766" alt="08-review-field-details" src="https://github.com/user-attachments/assets/875da020-bee1-45ae-b7e0-7a42e3b2a7bd" />
<img width="1296" height="836" alt="09-apply-result" src="https://github.com/user-attachments/assets/b7e2e20c-0805-47da-b70d-42b7a0d52095" />
<img width="400" height="760" alt="10-field-set-by-ai" src="https://github.com/user-attachments/assets/68318ff1-6a98-46b9-8924-24d77e4d7179" />
<img width="400" height="760" alt="11-field-detected-by-sync" src="https://github.com/user-attachments/assets/5fad1613-2dc6-425b-b781-111525dbfcc6" />

</details>

## Follow-ups and known limits

- A run that waits for a free worker shows no "Waiting to start" state.
- The model is not deterministic, so a later run can propose a different value.
- The token service must grant `:data-sensitivity` before this ships on real tokens.

## For the docs team

No file under `docs/` changes. New user-facing behavior: metadata generation in Data Studio > Data Model (generate modal, run progress, review modal, preview), field source labels, and "remove your value". New and changed API: `/api/ee/data-sensitivity/*`, `preview_ai_proposals` (`GET /api/field/:id`, `GET /api/table/:id/query_metadata`), `data_sensitivity_source` (field GET with `include_editable_data_model`, and the field PUT and reset-to-automatic responses), `POST /api/field/:id/reset-to-automatic`. AI usage analytics has a new source, "Metadata Generation".

🤖 Generated with [Claude Code](https://claude.com/claude-code)


