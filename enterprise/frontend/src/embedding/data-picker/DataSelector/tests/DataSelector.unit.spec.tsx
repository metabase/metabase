import userEvent from "@testing-library/user-event";
import { Suspense, startTransition, useState } from "react";
import type { ComponentProps } from "react";

import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { render, screen } from "__support__/ui";
import { delay, waitForRequestsToSettle } from "__support__/utils";
import { getEntityLookups } from "metabase/querying/common/components/DataSelector";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import { createMockDatabase, createMockTable } from "metabase-types/api/mocks";
import {
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { TableTrigger } from "../../TriggerComponents";
import { UnconnectedDataSelector } from "../DataSelector";

type DataSelectorProps = ComponentProps<typeof UnconnectedDataSelector>;
type TestProps = Partial<DataSelectorProps> & Pick<DataSelectorProps, "steps">;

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

  // Required props the connected wrappers normally inject. The falsy values
  // stand in for the `undefined`s these tests relied on before the conversion;
  // the `canSelect*` flags are unread here, since no `steps` array below
  // includes the bucket step.
  const DEFAULT_PROPS: Omit<DataSelectorProps, "steps"> = {
    triggerContentComponent: TableTrigger,
    canSelectModel: true,
    canSelectTable: true,
    canSelectQuestion: true,
    canSelectMetric: true,
    canSelectSemanticLayer: true,
    entityLookups: emptyLookups,
    databases: [],
    availableModels: [],
    hasLoadedDatabases: false,
    hasLoadedDatabasesWithTables: false,
    hasDataAccess: false,
    hasNestedQueriesEnabled: false,
    loading: false,
    loaded: false,
    allLoading: false,
    fetchDatabases: () => Promise.resolve(),
    fetchFields: () => Promise.resolve(createMockTable()),
    fetchQuestion: () => Promise.resolve(),
    fetchSchemas: () => Promise.resolve(),
    fetchSchemaTables: () => Promise.resolve(),
  };

  const DataSelector = (props: TestProps) => (
    <UnconnectedDataSelector {...DEFAULT_PROPS} {...props} />
  );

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
              steps={["DATABASE"]}
              hasLoadedDatabases
              triggerContentComponent={({ database }) => (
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
    const props: TestProps = {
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
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        triggerElement={<div />}
        databases={[MULTI_SCHEMA_DATABASE, SAMPLE_DATABASE, ANOTHER_DATABASE]}
        entityLookups={entityLookups}
        isOpen={true}
        setSourceFn={setTable}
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
    expect(setTable).toHaveBeenCalledWith({
      type: "table",
      id: MULTI_SCHEMA_TABLE1_ID,
    });
  });

  it("should fetch db, schema, and table progressively", async () => {
    const fetchDatabases = jest.fn();
    const fetchSchemas = jest.fn();
    const fetchSchemaTables = jest.fn();

    const props: TestProps = {
      steps: ["DATABASE", "SCHEMA", "TABLE"],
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
    rerender(<DataSelector {...props} loading />);
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();

    // select a db
    rerenderWith(lookupsWith({ schemas: {}, tables: {} }));

    expect(screen.getByText("Sample Database")).toBeInTheDocument();
    expect(screen.getByText("Multi-schema Database")).toBeInTheDocument();
    await userEvent.click(screen.getByText("Multi-schema Database"));

    // that triggers fetching schemas
    await delay(1);
    expect(fetchSchemas).toHaveBeenCalled();

    // select a schema
    rerenderWith(lookupsWith({ tables: {} }));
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
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        triggerElement={<div />}
        databases={[SAMPLE_DATABASE]}
        entityLookups={entityLookups}
        isOpen={true}
      />,
    );
    await delay(1); // state isn't updated until the next tick
    expect(await screen.findByText("Orders")).toBeInTheDocument();
  });

  it("shouldn't fetch databases until it's opened", async () => {
    const fetchDatabases = jest.fn();
    render(
      <DataSelector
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

  it("should expand multi-schema after clicking into single-schema", async () => {
    render(
      <DataSelector
        steps={["DATABASE", "SCHEMA", "TABLE"]}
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

  it("should open database picker with correct database selected", async () => {
    render(
      <DataSelector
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

  it("should skip schema when going to previous step", async () => {
    render(
      <DataSelector
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        databases={[SAMPLE_DATABASE, ANOTHER_DATABASE]}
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
        steps={["DATABASE", "SCHEMA", "TABLE"]}
        databases={[]}
        triggerElement={<div />}
        isOpen={true}
      />,
    );
    await waitForRequestsToSettle();

    expect(
      screen.getByText("To pick some data, you'll need to add some first"),
    ).toBeInTheDocument();
  });
});
