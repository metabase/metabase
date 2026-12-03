import userEvent from "@testing-library/user-event";

import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen } from "__support__/ui";
import { getEntityLookups } from "metabase/querying/common/components/DataSelector";
import { checkNotNull } from "metabase/utils/types";
import type { Database, InitialSyncStatus } from "metabase-types/api";
import { createMockDatabase, createMockTable } from "metabase-types/api/mocks";

import { DataSelectorTablePicker } from "./DataSelectorTablePicker";

const NOT_SYNCED_DB_STATUSES: InitialSyncStatus[] = ["aborted", "incomplete"];

interface SetupOpts {
  database: Database;
  onBack?: () => void;
}

const setup = (opts: SetupOpts) => {
  const state = createMockState({
    entities: createMockEntitiesState({ databases: [opts.database] }),
  });
  const lookups = getEntityLookups(state);
  const database = checkNotNull(lookups.database(opts.database.id));
  const schemas = lookups.databaseSchemas(database.id);
  const tables = lookups.databaseTables(database.id);
  const onChangeTable = jest.fn();

  renderWithProviders(
    <DataSelectorTablePicker
      selectedDatabase={database}
      schemas={schemas}
      tables={tables}
      hasInitialFocus
      onBack={opts.onBack}
      onChangeTable={onChangeTable}
    />,
    { storeInitialState: state },
  );

  return { onChangeTable };
};

describe("DataSelectorTablePicker", () => {
  it("goes back after the table picker reset commits", () => {
    const goBackToDatabase = jest.fn(() => {
      screen.getByRole("button", { name: "Choose database" }).focus();
    });

    renderWithProviders(
      <>
        <DataSelectorTablePicker
          schemas={[]}
          tables={[]}
          onBack={goBackToDatabase}
          onChangeTable={() => undefined}
        />
        <button type="button">Choose database</button>
      </>,
    );

    expect(goBackToDatabase).toHaveBeenCalledTimes(1);
    expect(
      screen.getByRole("button", { name: "Choose database" }),
    ).toHaveFocus();
  });

  it.each(NOT_SYNCED_DB_STATUSES)(
    "render a loading spinner when a table has initial_sync_status='%s'",
    (initial_sync_status) => {
      const database = createMockDatabase({
        tables: [createMockTable({ initial_sync_status })],
      });
      setup({ database });
      expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    },
  );

  it("don't render a loading spinner when a table has initial_sync_status='complete'", () => {
    const database = createMockDatabase({
      tables: [createMockTable({ initial_sync_status: "complete" })],
    });
    setup({ database });
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("when no table is in database", () => {
    const database = createMockDatabase({ tables: [] });
    setup({ database });
    expect(
      screen.getByText("No tables found in this database."),
    ).toBeInTheDocument();
    expect(screen.getByText(database.name)).toBeInTheDocument();
  });

  it("show tables in the database", () => {
    const table = createMockTable({ description: "This a table description" });
    const database = createMockDatabase({ tables: [table] });
    setup({ database });
    expect(screen.getByText(database.name)).toBeInTheDocument();
    expect(screen.getByText(table.display_name)).toBeInTheDocument();
  });

  it("shows a plain table icon and no info icon on every row, with or without a description", () => {
    const describedTable = createMockTable({
      id: 1,
      display_name: "Orders",
      description:
        "Confirmed Sample Company orders for a product, from a user.",
    });
    const undescribedTable = createMockTable({
      id: 2,
      display_name: "People",
    });
    const database = createMockDatabase({
      tables: [describedTable, undescribedTable],
    });
    setup({ database });

    expect(screen.getByText("Orders")).toBeInTheDocument();
    expect(screen.getByText("People")).toBeInTheDocument();
    expect(screen.getAllByLabelText("table icon")).toHaveLength(2);
    expect(screen.queryByLabelText("More info")).not.toBeInTheDocument();
  });

  it("goes back with Enter from the database back link without picking the table under the list cursor", async () => {
    const onBack = jest.fn();
    const database = createMockDatabase({ tables: [createMockTable()] });
    const { onChangeTable } = setup({ database, onBack });

    // highlight a table row, so an Enter that reaches the list would pick it
    await userEvent.keyboard("{ArrowDown}{ArrowDown}");
    // focus the database's back link
    await userEvent.tab();
    expect(screen.getByRole("button", { name: database.name })).toHaveFocus();
    await userEvent.keyboard("{Enter}");

    expect(onBack).toHaveBeenCalledTimes(1);
    expect(onChangeTable).not.toHaveBeenCalled();
  });

  it("goes back once with Space from the back link", async () => {
    const onBack = jest.fn();
    const database = createMockDatabase({ tables: [createMockTable()] });
    const { onChangeTable } = setup({ database, onBack });

    // focus the database's back link
    await userEvent.tab();
    expect(screen.getByRole("button", { name: database.name })).toHaveFocus();
    await userEvent.keyboard(" ");

    expect(onBack).toHaveBeenCalledTimes(1);
    expect(onChangeTable).not.toHaveBeenCalled();
  });
});
