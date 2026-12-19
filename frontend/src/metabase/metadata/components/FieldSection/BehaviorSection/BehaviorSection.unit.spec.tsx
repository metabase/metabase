import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupDatabaseEndpoints,
  setupUpdateFieldEndpointError,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import type { Field } from "metabase-types/api";
import {
  createMockDatabase,
  createMockField,
  createMockTable,
} from "metabase-types/api/mocks";

import { BehaviorSection } from "./BehaviorSection";

const NAME_FIELD = createMockField({
  id: 10,
  table_id: 1,
  name: "NAME",
  display_name: "Name",
  base_type: "type/Text",
});

type SetupOpts = {
  field?: Field;
  canSearchIndex?: boolean;
  disabled?: boolean;
  hasUpdateError?: boolean;
};

function setup({
  field = NAME_FIELD,
  canSearchIndex = true,
  disabled = false,
  hasUpdateError = false,
}: SetupOpts = {}) {
  if (hasUpdateError) {
    setupUpdateFieldEndpointError(field.id);
  }
  const table = createMockTable({ id: 1, db_id: 1, fields: [field] });
  setupDatabaseEndpoints(createMockDatabase({ id: 1, tables: [table] }));

  renderWithProviders(
    <>
      <BehaviorSection
        field={field}
        databaseId={1}
        canSearchIndex={canSearchIndex}
        disabled={disabled}
        onTrackMetadataChange={jest.fn()}
      />
      <UndoListing />
    </>,
  );
}

function getSearchSwitch() {
  return screen.getByRole("switch", { name: /Surface records in search/ });
}

async function getLastPutBody(field: Field): Promise<unknown> {
  const call = fetchMock.callHistory.lastCall(`field-${field.id}-put`);
  return call?.request?.json();
}

describe("BehaviorSection", () => {
  it("does not show the record search switch when the field cannot be indexed", () => {
    setup({ canSearchIndex: false });

    expect(
      screen.queryByRole("switch", { name: /Surface records in search/ }),
    ).not.toBeInTheDocument();
  });

  it("shows the record search switch with the field's current value", () => {
    setup({ field: { ...NAME_FIELD, search_indexed: true } });

    expect(getSearchSwitch()).toBeChecked();
    expect(
      screen.getByText("Find records of this table in search by this field"),
    ).toBeInTheDocument();
  });

  it("enables record search for the field", async () => {
    setup();

    await userEvent.click(getSearchSwitch());

    await waitFor(() => {
      expect(
        within(screen.getByTestId("undo-list")).getByText(
          "Records will show in search by Name",
        ),
      ).toBeInTheDocument();
    });
    expect(
      fetchMock.callHistory.calls(`field-${NAME_FIELD.id}-put`),
    ).toHaveLength(1);
    expect(await getLastPutBody(NAME_FIELD)).toEqual({ search_indexed: true });
  });

  it("disables record search for the field", async () => {
    const field = { ...NAME_FIELD, search_indexed: true };
    setup({ field });

    await userEvent.click(getSearchSwitch());

    await waitFor(() => {
      expect(
        within(screen.getByTestId("undo-list")).getByText(
          "Records will no longer show in search by Name",
        ),
      ).toBeInTheDocument();
    });
    expect(await getLastPutBody(field)).toEqual({ search_indexed: false });
  });

  it("shows an error toast when enabling record search fails", async () => {
    setup({ hasUpdateError: true });

    await userEvent.click(getSearchSwitch());

    await waitFor(() => {
      expect(
        within(screen.getByTestId("undo-list")).getByText(
          "Failed to enable record search for Name",
        ),
      ).toBeInTheDocument();
    });
  });

  it("disables the record search switch when the section is disabled", () => {
    setup({ disabled: true });

    expect(getSearchSwitch()).toBeDisabled();
  });
});
