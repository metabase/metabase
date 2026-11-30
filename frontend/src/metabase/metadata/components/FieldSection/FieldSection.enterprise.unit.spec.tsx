import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupDatabaseEndpoints,
  setupFieldValuesEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import type { MetadataEditEventDetail } from "metabase/metadata/pages/shared/analytics";
import { registerVisualizations } from "metabase/visualizations/register";
import type { Field, Table } from "metabase-types/api";
import {
  createMockFieldValues,
  createMockTableConformanceGroupSummary,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import {
  createOrdersQuantityField,
  createOrdersTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { FieldSection } from "./FieldSection";

registerVisualizations();

const QUANTITY_FIELD = createOrdersQuantityField();
const ORDERS_TABLE = createOrdersTable({ fields: [QUANTITY_FIELD] });
const SAMPLE_DB = createSampleDatabase({ tables: [ORDERS_TABLE] });

const TENANT_GROUP = createMockTableConformanceGroupSummary({
  member_count: 3,
  canonical_table_id: ORDERS_TABLE.id,
});
const TENANT_TABLE: Table = {
  ...ORDERS_TABLE,
  can_write: true,
  conformance_group: { ...TENANT_GROUP, tenant_group: TENANT_GROUP },
};
const SHARED_FIELD: Field = { ...QUANTITY_FIELD, is_shared: true };

type SetupOpts = {
  field?: Field;
  table?: Table;
};

function setup({ field = QUANTITY_FIELD, table = TENANT_TABLE }: SetupOpts) {
  setupDatabaseEndpoints(SAMPLE_DB);
  setupFieldValuesEndpoint(createMockFieldValues({ field_id: field.id }));
  fetchMock.post(`path:/api/field/${field.id}/dimension`, {});

  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ conformance_sync: true }),
  });
  setupEnterpriseOnlyPlugin("conformance_sync");

  renderWithProviders(
    <>
      <FieldSection
        field={field}
        table={table}
        getFieldHref={(fieldId) => `/field/${fieldId}`}
        onFieldValuesClick={jest.fn<void, []>()}
        onPreviewClick={jest.fn<void, []>()}
        onTrackMetadataChange={jest.fn<void, [MetadataEditEventDetail]>()}
      />
      <UndoListing />
    </>,
    { storeInitialState: createMockState({ settings }) },
  );
}

function getLastFieldUpdate(): unknown {
  const call = fetchMock.callHistory.lastCall(`field-${QUANTITY_FIELD.id}-put`);
  return call?.options.body ? JSON.parse(String(call.options.body)) : null;
}

async function selectOption(input: HTMLElement, name: string) {
  await userEvent.click(input);
  const listbox = within(await screen.findByRole("listbox"));
  await userEvent.click(listbox.getByText(name));
}

describe("FieldSection (conformance sync)", () => {
  it("does not offer sharing for a table that does not repeat in each schema", () => {
    setup({ table: { ...ORDERS_TABLE, can_write: true } });

    expect(
      screen.queryByPlaceholderText("Select where the values come from"),
    ).not.toBeInTheDocument();
    expect(screen.queryByTestId("shared-field-note")).not.toBeInTheDocument();
  });

  it("asks before it shares the values of a field, then marks the field", async () => {
    setup({});

    await selectOption(
      screen.getByPlaceholderText("Select where the values come from"),
      "Shared across 3 shards",
    );

    const modal = within(await screen.findByRole("dialog"));
    expect(
      modal.getByText(/will see the values of this field from all of them/),
    ).toBeInTheDocument();
    expect(getLastFieldUpdate()).toBeNull();

    await userEvent.click(modal.getByRole("button", { name: "Share values" }));

    await waitFor(() => {
      expect(getLastFieldUpdate()).toEqual({ is_shared: true });
    });
  });

  it("says how many tables a change of a shared field reaches, and unmarks it without asking", async () => {
    setup({ field: SHARED_FIELD });

    expect(screen.getByTestId("shared-field-note")).toHaveTextContent(
      "apply to all 3 shards",
    );

    await selectOption(
      screen.getByPlaceholderText("Select where the values come from"),
      "Per shard",
    );

    await waitFor(() => {
      expect(getLastFieldUpdate()).toEqual({ is_shared: false });
    });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  it("says which permission is missing when the user cannot share the field", async () => {
    setup({});
    fetchMock.modifyRoute(`field-${QUANTITY_FIELD.id}-put`, {
      response: { status: 403 },
    });

    await selectOption(
      screen.getByPlaceholderText("Select where the values come from"),
      "Shared across 3 shards",
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Share values" }),
    );

    await waitFor(() => {
      expect(
        within(screen.getByTestId("undo-list")).getByText(
          "You need permission to manage the metadata of all 3 shards to change how Quantity is shared",
        ),
      ).toBeInTheDocument();
    });
  });
});
