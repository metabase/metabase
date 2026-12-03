import userEvent from "@testing-library/user-event";
import { Suspense, startTransition, useState } from "react";
import type { ComponentProps } from "react";

import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { getIcon, render, screen } from "__support__/ui";
import { delay } from "__support__/utils";
import {
  UnconnectedDataSelector as DataSelector,
  getEntityLookups,
} from "metabase/querying/common/components/DataSelector";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import type { DatabaseId } from "metabase-types/api";
import { createMockDatabase, createMockTable } from "metabase-types/api/mocks";
import {
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

type DataSelectorProps = ComponentProps<typeof DataSelector>;

const MULTI_SCHEMA_DB_ID = 2;
const MULTI_SCHEMA_TABLE1_ID = 100;
const MULTI_SCHEMA_TABLE2_ID = 101;

const OTHER_MULTI_SCHEMA_DB_ID = 3;
const OTHER_MULTI_SCHEMA_TABLE1_ID = 200;
const OTHER_MULTI_SCHEMA_TABLE2_ID = 201;

const EMPTY_DB_ID = 4;

describe("DataSelector", () => {
  const databases = [
    createSampleDatabase(),
    createMockDatabase({
      id: MULTI_SCHEMA_DB_ID,
      name: "Multi-schema Database",
      tables: [
        createMockTable({
          id: MULTI_SCHEMA_TABLE1_ID,
          db_id: MULTI_SCHEMA_DB_ID,
          schema: "first_schema",
          display_name: "Table in First Schema",
        }),
        createMockTable({
          id: MULTI_SCHEMA_TABLE2_ID,
          db_id: MULTI_SCHEMA_DB_ID,
          schema: "second_schema",
          display_name: "Table in Second Schema",
        }),
      ],
    }),
    createMockDatabase({
      id: OTHER_MULTI_SCHEMA_DB_ID,
      name: "Other Multi-schema Database",
      tables: [
        createMockTable({
          id: OTHER_MULTI_SCHEMA_TABLE1_ID,
          db_id: OTHER_MULTI_SCHEMA_DB_ID,
          schema: "other_first_schema",
        }),
        createMockTable({
          id: OTHER_MULTI_SCHEMA_TABLE2_ID,
          db_id: OTHER_MULTI_SCHEMA_DB_ID,
          schema: "other_second_schema",
        }),
      ],
    }),
    createMockDatabase({
      id: EMPTY_DB_ID,
      name: "Sample Empty Database",
      tables: [],
    }),
  ];

  const entities = createMockEntitiesState({ databases });
  // Each stage of loading is a store with fewer records in it.
  const lookupsWith = (overrides: Partial<typeof entities> = {}) =>
    getEntityLookups(
      createMockState({ entities: { ...entities, ...overrides } }),
    );
  const entityLookups = lookupsWith();
  const emptyLookups = getEntityLookups(
    createMockState({ entities: createMockEntitiesState({}) }),
  );

  const SAMPLE_DATABASE = checkNotNull(entityLookups.database(SAMPLE_DB_ID));
  const ANOTHER_DATABASE = checkNotNull(entityLookups.database(EMPTY_DB_ID));
  const MULTI_SCHEMA_DATABASE = checkNotNull(
    entityLookups.database(MULTI_SCHEMA_DB_ID),
  );
  const OTHER_MULTI_SCHEMA_DATABASE = checkNotNull(
    entityLookups.database(OTHER_MULTI_SCHEMA_DB_ID),
  );

  const defaultProps: DataSelectorProps = {
    steps: ["DATABASE"],
    entityLookups: emptyLookups,
    databases: [],
    hasLoadedDatabases: false,
    hasLoadedDatabasesWithTables: false,
    hasDataAccess: false,
    fetchDatabases: jest.fn(),
    fetchFields: jest.fn(),
    fetchSchemas: jest.fn(),
    fetchSchemaTables: jest.fn(),
  };

  it("keeps the selected database when a pending selection is discarded", async () => {
    const pending = defer<void>();

    function PendingDatabase(): never {
      throw pending.promise;
    }

    function Picker() {
      const [isLoading, setIsLoading] = useState(false);
      const [isCanceled, setIsCanceled] = useState(false);
      const showPending = isLoading && !isCanceled;

      return (
        <>
          <button onClick={() => startTransition(() => setIsLoading(true))}>
            Load another database
          </button>
          <button onClick={() => setIsCanceled(true)}>Cancel loading</button>
          <Suspense fallback={<div>Loading database</div>}>
            <DataSelector
              {...defaultProps}
              steps={["DATABASE"]}
              hasLoadedDatabases
              getTriggerElementContent={({ database }) => (
                <span>Selected database: {database?.name}</span>
              )}
              databases={[SAMPLE_DATABASE, MULTI_SCHEMA_DATABASE]}
              selectedDatabaseId={
                showPending ? MULTI_SCHEMA_DB_ID : SAMPLE_DB_ID
              }
            />
            {showPending && <PendingDatabase />}
          </Suspense>
        </>
      );
    }

    render(<Picker />);
    expect(
      screen.getByText("Selected database: Sample Database"),
    ).toBeVisible();
    await userEvent.click(
      screen.getByRole("button", { name: "Load another database" }),
    );
    expect(
      screen.getByText("Selected database: Sample Database"),
    ).toBeVisible();
    await userEvent.click(
      screen.getByRole("button", { name: "Cancel loading" }),
    );
    expect(
      screen.getByText("Selected database: Sample Database"),
    ).toBeVisible();
  });

  it("refreshes the displayed databases when the options change without new metadata", async () => {
    const props: DataSelectorProps = {
      ...defaultProps,
      steps: ["DATABASE"],
      triggerElement: <div />,
      isOpen: true,
      hasDataAccess: true,
      hasLoadedDatabases: true,
      selectedDatabaseId: SAMPLE_DB_ID,
    };
    const { rerender } = render(
      <DataSelector {...props} databases={[SAMPLE_DATABASE]} />,
    );
    expect(await screen.findByText("Sample Database")).toBeInTheDocument();

    rerender(<DataSelector {...props} databases={[MULTI_SCHEMA_DATABASE]} />);
    expect(screen.getByText("Multi-schema Database")).toBeInTheDocument();
    expect(screen.queryByText("Sample Database")).not.toBeInTheDocument();
  });

  it("should allow selecting db, schema, and table", async () => {
    const setTable = jest.fn();
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        combineDatabaseSchemaSteps
        triggerElement={<div />}
        databases={[MULTI_SCHEMA_DATABASE, SAMPLE_DATABASE, ANOTHER_DATABASE]}
        entityLookups={entityLookups}
        isOpen={true}
        setSourceTableFn={setTable}
      />,
    );

    // displays dbs
    expect(
      await screen.findByText("Multi-schema Database"),
    ).toBeInTheDocument();
    expect(screen.getByText("Sample Database")).toBeInTheDocument();
    expect(screen.getByText("Sample Empty Database")).toBeInTheDocument();

    // clicking reveals schemas
    await userEvent.click(screen.getByText("Multi-schema Database"));
    expect(screen.getByText("First Schema")).toBeInTheDocument();
    expect(screen.getByText("Second Schema")).toBeInTheDocument();

    // but the databases are still displayed
    expect(screen.getByText("Multi-schema Database")).toBeInTheDocument();
    expect(screen.getByText("Sample Database")).toBeInTheDocument();
    expect(screen.getByText("Sample Empty Database")).toBeInTheDocument();

    // clicking shows the table
    await userEvent.click(screen.getByText("First Schema"));
    expect(screen.getByText("Table in First Schema")).toBeInTheDocument();

    // db and schema are still visible
    expect(screen.getByText("Multi-schema Database")).toBeInTheDocument();
    expect(screen.getByText("First Schema")).toBeInTheDocument();

    // but other schema is hidden
    expect(screen.queryByText("Second Schema")).not.toBeInTheDocument();

    // clicking on the table
    await userEvent.click(screen.getByText("Table in First Schema"));
    const [tableId] = setTable.mock.calls[0];
    expect(tableId).toEqual(MULTI_SCHEMA_TABLE1_ID);
  });

  it("should fetch db, schema, and table progressively", async () => {
    const fetchDatabases = jest.fn();
    const fetchSchemas = jest.fn();
    const fetchSchemaTables = jest.fn();

    const props: DataSelectorProps = {
      ...defaultProps,
      steps: ["DATABASE", "SCHEMA", "TABLE"],
      combineDatabaseSchemaSteps: true,
      triggerElement: <div />,
      databases: [],
      entityLookups: emptyLookups,
      isOpen: true,
      fetchDatabases,
      fetchSchemas,
      fetchSchemaTables,
    };

    const { rerender } = render(<DataSelector {...props} />);

    // we call rerenderWith to add more data after a fetch function was called
    const rerenderWith = (nextLookups: typeof entityLookups) => {
      rerender(
        <DataSelector
          {...props}
          entityLookups={nextLookups}
          databases={Object.values(entities.databases)}
        />,
      );
    };

    // on initial load, we fetch databases
    await delay(1);
    expect(fetchDatabases).toHaveBeenCalled();

    // select a db
    rerenderWith(lookupsWith({ schemas: {}, tables: {}, fields: {} }));

    expect(screen.getByText("Sample Database")).toBeInTheDocument();
    expect(screen.getByText("Multi-schema Database")).toBeInTheDocument();
    await userEvent.click(screen.getByText("Multi-schema Database"));

    // that triggers fetching schemas
    await delay(1);
    expect(fetchSchemas).toHaveBeenCalled();

    // select a schema
    rerenderWith(lookupsWith({ tables: {}, fields: {} }));
    expect(screen.getByText("First Schema")).toBeInTheDocument();
    expect(screen.getByText("Second Schema")).toBeInTheDocument();
    await userEvent.click(screen.getByText("Second Schema"));

    // that triggers fetching tables
    await delay(1);
    expect(fetchSchemaTables).toHaveBeenCalled();

    // table is displayed
    rerenderWith(entityLookups);
    expect(screen.getByText("Table in Second Schema")).toBeInTheDocument();
  });

  it("should skip db and schema steps if there's only one option", async () => {
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        combineDatabaseSchemaSteps
        triggerElement={<div />}
        databases={[SAMPLE_DATABASE]}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );
    await delay(1); // state isn't updated until the next tick
    expect(await screen.findByText("Orders")).toBeInTheDocument();
  });

  it("should not select a database when there are several to choose from", async () => {
    const setDatabaseFn = jest.fn<void, [DatabaseId]>();
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE"]}
        triggerElement={<div />}
        databases={[SAMPLE_DATABASE, ANOTHER_DATABASE]}
        entityLookups={entityLookups}
        isOpen={true}
        setDatabaseFn={setDatabaseFn}
      />,
    );
    await delay(1); // state isn't updated until the next tick

    expect(await screen.findByText(SAMPLE_DATABASE.name)).toBeInTheDocument();
    expect(screen.getByText(ANOTHER_DATABASE.name)).toBeInTheDocument();
    expect(setDatabaseFn).not.toHaveBeenCalled();
  });

  it("should select the only enabled database", async () => {
    const setDatabaseFn = jest.fn<void, [DatabaseId]>();
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE"]}
        triggerElement={<div />}
        databases={[SAMPLE_DATABASE, ANOTHER_DATABASE]}
        databaseIsDisabled={(database) => database.id !== ANOTHER_DATABASE.id}
        entityLookups={entityLookups}
        isOpen={true}
        setDatabaseFn={setDatabaseFn}
      />,
    );
    await delay(1); // state isn't updated until the next tick

    expect(setDatabaseFn).toHaveBeenCalledTimes(1);
    expect(setDatabaseFn).toHaveBeenCalledWith(ANOTHER_DATABASE.id);
  });

  it("should auto-advance past a single schema that loads asynchronously", async () => {
    // Reproduces a flake in the native editor's table picker for single-schema
    // databases (e.g. Mongo): when the schema list arrives *after* the picker
    // has already switched to the schema step, the lone schema must still be
    // auto-selected so the user lands on the table list rather than getting
    // stranded on the schema step.
    const fetchDatabases = jest.fn();
    const fetchSchemas = jest.fn();
    const fetchSchemaTables = jest.fn();

    const entitiesWithoutTables = createMockEntitiesState({
      databases: [createMockDatabase({ id: SAMPLE_DB_ID, tables: [] })],
    });
    const lookupsWithoutTables = getEntityLookups(
      createMockState({ entities: entitiesWithoutTables }),
    );

    const props: DataSelectorProps = {
      ...defaultProps,
      steps: ["SCHEMA", "TABLE"],
      selectedDatabaseId: SAMPLE_DB_ID,
      triggerElement: <div />,
      isOpen: true,
      fetchDatabases,
      fetchSchemas,
      fetchSchemaTables,
    };

    const { rerender } = render(
      <DataSelector
        {...props}
        databases={[checkNotNull(lookupsWithoutTables.database(SAMPLE_DB_ID))]}
        entityLookups={lookupsWithoutTables}
      />,
    );

    // entering the schema step triggers a schema fetch
    await delay(1);
    expect(fetchSchemas).toHaveBeenCalled();
    expect(screen.queryByText("Orders")).not.toBeInTheDocument();

    // the schema (and its tables) arrive asynchronously
    rerender(
      <DataSelector
        {...props}
        databases={[checkNotNull(entityLookups.database(SAMPLE_DB_ID))]}
        entityLookups={entityLookups}
      />,
    );

    expect(await screen.findByText("Orders")).toBeInTheDocument();
  });

  it("shouldn't fetch databases until it's opened", async () => {
    const fetchDatabases = jest.fn();
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE"]}
        triggerElement={<div>button</div>}
        entityLookups={emptyLookups}
        databases={[]}
        fetchDatabases={fetchDatabases}
      />,
    );
    expect(fetchDatabases).not.toHaveBeenCalled();
    await userEvent.click(screen.getByText("button"));
    await delay(1); // fetchDatabases hasn't been called until the next tick
    expect(fetchDatabases).toHaveBeenCalled();
  });

  it("should click into a single-schema db after expanding a multi-schema db", async () => {
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        combineDatabaseSchemaSteps
        triggerElement={<div />}
        databases={[MULTI_SCHEMA_DATABASE, SAMPLE_DATABASE]}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );

    await userEvent.click(screen.getByText("Multi-schema Database"));
    expect(screen.getByText("First Schema")).toBeInTheDocument();
    await userEvent.click(screen.getByText("Sample Database"));
    await delay(1);
    expect(await screen.findByText("Orders")).toBeInTheDocument();
  });

  it("should expand multi-schema after clicking into single-schema", async () => {
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        combineDatabaseSchemaSteps
        triggerElement={<div />}
        databases={[MULTI_SCHEMA_DATABASE, SAMPLE_DATABASE]}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );

    await userEvent.click(screen.getByText("Sample Database"));
    await delay(1);
    // check that tables are listed
    expect(await screen.findByText("Orders")).toBeInTheDocument();
    // click header to return to db list
    await userEvent.click(screen.getByText("Sample Database"));
    // click on a multi-schema db
    await userEvent.click(screen.getByText("Multi-schema Database"));
    // see schema appear and click to view tables for good measure
    await userEvent.click(screen.getByText("First Schema"));
    await delay(1);
    expect(screen.getByText("Table in First Schema")).toBeInTheDocument();
  });

  it("should expand schemas after viewing tables on a single-schema db", async () => {
    // This is the same and the previous test except that it first opens/closes
    // the multi-schema db. This left some lingering traces in component state
    // which caused a bug that the previous test didn't catch.
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        combineDatabaseSchemaSteps
        triggerElement={<div />}
        databases={[MULTI_SCHEMA_DATABASE, SAMPLE_DATABASE]}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );

    // expand a multi-schema db to make sure it's schemas are loaded
    await userEvent.click(screen.getByText("Multi-schema Database"));
    expect(screen.getByText("First Schema")).toBeInTheDocument();
    expect(screen.getByText("Second Schema")).toBeInTheDocument();

    // click into a single schema db, check for a table, and then return to db list
    await userEvent.click(screen.getByText("Sample Database"));
    await delay(1);
    expect(await screen.findByText("Orders")).toBeInTheDocument();
    await userEvent.click(screen.getByText("Sample Database"));

    // expand multi-schema db
    await userEvent.click(screen.getByText("Multi-schema Database"));
    // see schema appear and click to view tables for good measure
    await userEvent.click(screen.getByText("First Schema"));
    await delay(1);
    expect(screen.getByText("Table in First Schema")).toBeInTheDocument();
  });

  it("should collapse expanded list of db's schemas", async () => {
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        combineDatabaseSchemaSteps
        triggerElement={<div />}
        databases={[MULTI_SCHEMA_DATABASE, SAMPLE_DATABASE]}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );

    expect(screen.getByText("Sample Database")).toBeInTheDocument();
    await userEvent.click(screen.getByText("Multi-schema Database"));
    // check that schemas are listed
    expect(screen.getByText("First Schema")).toBeInTheDocument();
    expect(screen.getByText("Second Schema")).toBeInTheDocument();
    // check for chevron icon
    expect(getIcon("chevronup")).toBeInTheDocument();

    // collapse db
    await userEvent.click(screen.getByText("Multi-schema Database"));
    // schemas are hidden, but databases are still shown
    expect(screen.queryByText("First Schema")).not.toBeInTheDocument();
    expect(screen.queryByText("Second Schema")).not.toBeInTheDocument();
    expect(screen.getByText("Sample Database")).toBeInTheDocument();
    expect(screen.getByText("Multi-schema Database")).toBeInTheDocument();
    // check for chevron icon
    expect(getIcon("chevrondown")).toBeInTheDocument();
  });

  it("should auto-advance past db and schema in field picker", async () => {
    render(
      <DataSelector
        {...defaultProps}
        steps={["SCHEMA", "TABLE", "FIELD"]}
        selectedDatabaseId={SAMPLE_DATABASE.id}
        databases={[SAMPLE_DATABASE]}
        triggerElement={<div />}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );
    await delay(1);

    expect(await screen.findByText("Orders")).toBeInTheDocument();
  });

  it("should select schema in field picker", async () => {
    render(
      <DataSelector
        {...defaultProps}
        steps={["SCHEMA", "TABLE", "FIELD"]}
        selectedDatabaseId={MULTI_SCHEMA_DATABASE.id}
        databases={[MULTI_SCHEMA_DATABASE]}
        triggerElement={<div />}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );

    await userEvent.click(screen.getByText("First Schema"));
    expect(screen.getByText("Table in First Schema")).toBeInTheDocument();
  });

  it("should open database picker with correct database selected", async () => {
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE"]}
        databases={[SAMPLE_DATABASE, MULTI_SCHEMA_DATABASE]}
        selectedDatabaseId={SAMPLE_DATABASE.id}
        triggerElement={<div />}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );

    expect(
      await screen.findByRole("heading", { name: "Sample Database" }),
    ).toBeInTheDocument();
  });

  it("should move between selected multi-schema dbs", async () => {
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        databases={[MULTI_SCHEMA_DATABASE, OTHER_MULTI_SCHEMA_DATABASE]}
        combineDatabaseSchemaSteps
        triggerElement={<div />}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );

    await userEvent.click(screen.getByText("Multi-schema Database"));
    expect(screen.getByText("First Schema")).toBeInTheDocument();
    expect(screen.getByText("Second Schema")).toBeInTheDocument();

    await userEvent.click(screen.getByText("Other Multi-schema Database"));
    expect(screen.getByText("Other First Schema")).toBeInTheDocument();
    expect(screen.getByText("Other Second Schema")).toBeInTheDocument();
  });

  it("should skip schema when going to previous step", async () => {
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        databases={[SAMPLE_DATABASE, ANOTHER_DATABASE]}
        combineDatabaseSchemaSteps
        triggerElement={<div />}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );

    // click into the first db
    await userEvent.click(screen.getByText("Sample Database"));
    await delay(1);
    expect(screen.getByText("Orders")).toBeInTheDocument();

    // click to go back
    await userEvent.click(screen.getByText("Sample Database"));
    expect(screen.getByText("Sample Empty Database")).toBeInTheDocument();

    // click back in
    await userEvent.click(screen.getByText("Sample Database"));
    await delay(1);
    expect(screen.getByText("Orders")).toBeInTheDocument();
  });

  it("shows an empty state without any databases", async () => {
    render(
      <DataSelector
        {...defaultProps}
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        databases={[]}
        triggerElement={<div />}
        isOpen={true}
      />,
    );

    expect(
      await screen.findByText(
        "To pick some data, you'll need to add some first",
      ),
    ).toBeInTheDocument();
  });
});
