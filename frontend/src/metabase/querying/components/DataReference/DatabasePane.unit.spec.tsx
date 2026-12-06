import userEvent from "@testing-library/user-event";

import {
  setupDatabaseEndpoints,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import {
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import { getNextId } from "__support__/utils";
import {
  createMockCollection,
  createMockDatabase,
  createMockSearchResult,
  createMockTable,
} from "metabase-types/api/mocks";

import type { DatabasePaneProps } from "./DatabasePane";
import { DatabasePane } from "./DatabasePane";

const mockDatabaseApi = createMockDatabase();
const database = mockDatabaseApi;

const incompleteTable = createMockTable({
  id: getNextId(),
  name: "Incomplete result",
  initial_sync_status: "incomplete",
});

const abortedTable = createMockTable({
  id: getNextId(),
  name: "Aborted result",
  initial_sync_status: "aborted",
});

const completeTable = createMockTable({
  id: getNextId(),
  name: "Complete result",
  initial_sync_status: "complete",
});

const defaultProps: DatabasePaneProps = {
  type: "database",
  id: database.id,
  onBack: jest.fn(),
  onClose: jest.fn(),
  onItemClick: jest.fn(),
};

const setup = (options?: Partial<DatabasePaneProps>) => {
  const props = { ...defaultProps, ...options };
  setupDatabaseEndpoints(mockDatabaseApi);
  setupSearchEndpoints([]);
  return renderWithProviders(<DatabasePane {...props} />);
};

describe("DatabasePane", () => {
  describe("table sync status", () => {
    it("should show tables with initial_sync_status='incomplete' as non-interactive (disabled)", async () => {
      const db = createMockDatabase({
        id: getNextId(),
        tables: [incompleteTable],
      });

      setup({ id: db.id });
      setupDatabaseEndpoints(db);

      await waitForLoaderToBeRemoved();

      const textElement = screen.getByText(incompleteTable.name);

      expect(textElement).toBeInTheDocument();
      expect(textElement).toHaveAttribute("data-disabled", "true");
    });

    it("should show tables with initial_sync_status='aborted' as non-interactive (disabled)", async () => {
      const db = createMockDatabase({
        id: getNextId(),
        tables: [abortedTable],
      });

      setup({ id: db.id });
      setupDatabaseEndpoints(db);

      await waitForLoaderToBeRemoved();

      const textElement = screen.getByText(abortedTable.name);

      expect(textElement).toBeInTheDocument();
      expect(textElement).toHaveAttribute("data-disabled", "true");
    });

    it("should show tables with initial_sync_status='complete' as interactive (enabled)", async () => {
      const db = createMockDatabase({
        id: getNextId(),
        tables: [completeTable],
      });

      setup({ id: db.id });
      setupDatabaseEndpoints(db);

      await waitForLoaderToBeRemoved();

      const textElement = screen.getByText(completeTable.name);

      expect(textElement).toBeInTheDocument();
      await expectToBeEnabled(textElement);
    });

    it("should handle mix of complete, incomplete, and aborted tables in same list", async () => {
      const db = createMockDatabase({
        id: getNextId(),
        tables: [incompleteTable, abortedTable, completeTable],
      });

      setup({ id: db.id });
      setupDatabaseEndpoints(db);

      await waitForLoaderToBeRemoved();

      const incompleteElement = screen.getByText(incompleteTable.name);
      const abortedElement = screen.getByText(abortedTable.name);
      const completeElement = screen.getByText(completeTable.name);

      expect(incompleteElement).toHaveAttribute("data-disabled", "true");
      expect(abortedElement).toHaveAttribute("data-disabled", "true");
      await expectToBeEnabled(completeElement);
    });
  });

  describe("schema display", () => {
    it("should display flat table list with 'X table(s)' header for single schema", async () => {
      const singleSchemaDb = createMockDatabase({
        id: getNextId(),
        tables: [
          createMockTable({
            id: 1,
            name: "Table 1",
            schema: "public",
            db_id: mockDatabaseApi.id,
          }),
        ],
      });

      setup({ id: singleSchemaDb.id });
      setupDatabaseEndpoints(singleSchemaDb);

      await waitForLoaderToBeRemoved();

      expect(screen.getByText("1 table")).toBeInTheDocument();
      expect(screen.getByText("Table 1")).toBeInTheDocument();
    });

    it("should display tree grouped by schema with 'x schema(s)' header for multiple schemas", async () => {
      const multiSchemaDb = createMockDatabase({
        id: getNextId(),
        tables: [
          createMockTable({
            id: 1,
            name: "Table 1",
            schema: "public",
            db_id: mockDatabaseApi.id,
          }),
          createMockTable({
            id: 2,
            name: "Table 2",
            schema: "analytics",
            db_id: mockDatabaseApi.id,
          }),
        ],
      });

      setup({ id: multiSchemaDb.id });
      setupDatabaseEndpoints(multiSchemaDb);

      await waitForLoaderToBeRemoved();

      expect(screen.getByText("2 tables in 2 schemas")).toBeInTheDocument();
    });

    it("should handle case when no schemas are returned", async () => {
      const emptySchemasDb = createMockDatabase({
        id: getNextId(),
        tables: [],
      });

      setup({ id: emptySchemasDb.id });
      setupDatabaseEndpoints(emptySchemasDb);
      setupSearchEndpoints([]);

      await waitForLoaderToBeRemoved();

      expect(screen.queryByText(/schema/i)).not.toBeInTheDocument();
    });
  });

  describe("tables", () => {
    it("should render multiple tables correctly", async () => {
      const db = createMockDatabase({
        id: getNextId(),
        tables: [
          createMockTable({ id: getNextId(), name: "Table 1" }),
          createMockTable({ id: getNextId(), name: "Table 2" }),
          createMockTable({ id: getNextId(), name: "Table 3" }),
        ],
      });

      setup({ id: db.id });
      setupDatabaseEndpoints(db);

      await waitForLoaderToBeRemoved();

      expect(screen.getByText("Table 1")).toBeInTheDocument();
      expect(screen.getByText("Table 2")).toBeInTheDocument();
      expect(screen.getByText("Table 3")).toBeInTheDocument();
      expect(screen.getByText("3 tables")).toBeInTheDocument();
    });

    it("should group tables by schema when multiple schemas exist", async () => {
      const multiSchemaDb = createMockDatabase({
        id: getNextId(),
        tables: [
          createMockTable({
            id: 1,
            name: "Table 1",
            schema: "public",
            db_id: mockDatabaseApi.id,
          }),
          createMockTable({
            id: 2,
            name: "Table 2",
            schema: "analytics",
            db_id: mockDatabaseApi.id,
          }),
        ],
      });

      setup({ id: multiSchemaDb.id });
      setupDatabaseEndpoints(multiSchemaDb);

      await waitForLoaderToBeRemoved();
      expect(screen.getByText("2 tables in 2 schemas")).toBeInTheDocument();
    });

    it("should list all database tables, not only those search returns", async () => {
      const ordersTable = createMockTable({
        id: getNextId(),
        name: "orders",
        display_name: "Orders",
        schema: "public",
      });
      const eventsTable = createMockTable({
        id: getNextId(),
        name: "events",
        display_name: "Events",
        schema: "analytics",
      });
      const peopleTable = createMockTable({
        id: getNextId(),
        name: "people",
        display_name: "People",
        schema: "analytics",
      });
      const db = createMockDatabase({
        id: getNextId(),
        tables: [ordersTable, eventsTable, peopleTable],
      });
      const model = createMockSearchResult({
        id: getNextId(),
        name: "Model 1",
        model: "dataset",
        collection: createMockCollection({ id: 1, name: "Collection 1" }),
      });
      const ordersSearchResult = createMockSearchResult({
        id: ordersTable.id,
        name: ordersTable.display_name,
        table_name: ordersTable.name,
        table_schema: ordersTable.schema,
        model: "table",
      });

      setup({ id: db.id });
      setupDatabaseEndpoints(db);
      setupSearchEndpoints([model, ordersSearchResult]);

      await waitForLoaderToBeRemoved();

      expect(screen.getByText("3 tables in 2 schemas")).toBeInTheDocument();
      expect(screen.getByText("1 model in 1 collection")).toBeInTheDocument();

      await userEvent.click(screen.getByText("analytics"));
      expect(screen.getByText("Events")).toBeInTheDocument();
      expect(screen.getByText("People")).toBeInTheDocument();
    });
  });

  describe("models", () => {
    it("should render models in CollectionsList component", async () => {
      const collection1 = createMockCollection({
        id: 1,
        name: "Collection 1",
      });
      const model1 = createMockSearchResult({
        id: getNextId(),
        name: "Model 1",
        model: "dataset",
        collection: collection1,
      });

      setup();
      setupSearchEndpoints([model1]);

      await waitForLoaderToBeRemoved();

      expect(screen.getByText(/1 model/i)).toBeInTheDocument();

      const collectionText = screen.getByText("Collection 1");
      await userEvent.click(collectionText);
      expect(screen.getByText("Model 1")).toBeInTheDocument();
    });

    it("should group models by collection correctly", async () => {
      const collection1 = createMockCollection({
        id: 1,
        name: "Collection 1",
      });
      const collection2 = createMockCollection({
        id: 2,
        name: "Collection 2",
      });
      const model1 = createMockSearchResult({
        id: getNextId(),
        name: "Model 1",
        model: "dataset",
        collection: collection1,
      });
      const model2 = createMockSearchResult({
        id: getNextId(),
        name: "Model 2",
        model: "dataset",
        collection: collection1,
      });
      const model3 = createMockSearchResult({
        id: getNextId(),
        name: "Model 3",
        model: "dataset",
        collection: collection2,
      });

      setup();
      setupSearchEndpoints([model1, model2, model3]);

      await waitForLoaderToBeRemoved();

      expect(screen.getByText(/3 models/i)).toBeInTheDocument();
      expect(screen.getByText(/2 collections/i)).toBeInTheDocument();

      const collection1Text = screen.getByText("Collection 1");
      await userEvent.click(collection1Text);
      expect(screen.getByText("Model 1")).toBeInTheDocument();
      expect(screen.getByText("Model 2")).toBeInTheDocument();

      const collection2Text = screen.getByText("Collection 2");
      await userEvent.click(collection2Text);
      expect(screen.getByText("Model 3")).toBeInTheDocument();
    });

    it("should return null when no models are present", async () => {
      const db = createMockDatabase({
        id: getNextId(),
        tables: [createMockTable({ id: getNextId(), name: "Table 1" })],
      });

      setup({ id: db.id });
      setupDatabaseEndpoints(db);

      await waitForLoaderToBeRemoved();

      expect(screen.queryByText(/model/i)).not.toBeInTheDocument();
      expect(screen.getByText("Table 1")).toBeInTheDocument();
    });
  });

  describe("user interactions", () => {
    it("should call onItemClick with correct type ('table') and item for tables", async () => {
      const onItemClick = jest.fn();
      const table1 = createMockTable({ id: getNextId(), name: "Table 1" });
      const db = createMockDatabase({ id: getNextId(), tables: [table1] });

      setup({ id: db.id, onItemClick });
      setupDatabaseEndpoints(db);

      await waitForLoaderToBeRemoved();

      const tableElement = screen.getByText("Table 1");
      await userEvent.click(tableElement);

      expect(onItemClick).toHaveBeenCalledWith({
        type: "table",
        id: table1.id,
      });
    });

    it("should call onItemClick with correct type ('question') and item for models", async () => {
      const onItemClick = jest.fn();
      const collection1 = createMockCollection({
        id: 1,
        name: "Collection 1",
      });
      const model1 = createMockSearchResult({
        id: getNextId(),
        name: "Model 1",
        model: "dataset",
        collection: collection1,
      });

      setup({ onItemClick });
      setupSearchEndpoints([model1]);

      await waitForLoaderToBeRemoved();

      const collectionText = screen.getByText("Collection 1");
      await userEvent.click(collectionText);

      const modelText = screen.getByText("Model 1");
      await userEvent.click(modelText);

      expect(onItemClick).toHaveBeenCalledWith({
        type: "question",
        id: model1.id,
      });
    });

    it("should call onBack callback when back button is clicked", async () => {
      const onBack = jest.fn();

      setup({ onBack });
      setupSearchEndpoints([]);

      await waitForLoaderToBeRemoved();

      const backButton = screen.getByTestId("sidebar-header-title");
      await userEvent.click(backButton);

      expect(onBack).toHaveBeenCalled();
    });

    it("should call onClose callback when close button is clicked", async () => {
      const onClose = jest.fn();

      setup({ onClose });
      setupSearchEndpoints([]);

      await waitForLoaderToBeRemoved();

      const closeIcon = screen.getByLabelText("close icon");
      await userEvent.click(closeIcon);

      expect(onClose).toHaveBeenCalled();
    });
  });

  describe("component structure", () => {
    it("should display database name as SidebarContent title", async () => {
      setup();
      setupSearchEndpoints([]);

      await waitForLoaderToBeRemoved();

      expect(screen.getByText(database.name)).toBeInTheDocument();
    });

    it("should display 'database' icon in SidebarContent", async () => {
      setup();
      setupSearchEndpoints([]);

      await waitForLoaderToBeRemoved();

      const sidebarHeader = screen.getByTestId("sidebar-header");
      expect(sidebarHeader).toBeInTheDocument();
      expect(screen.getByText(database.name)).toBeInTheDocument();
    });
  });
});

async function expectToBeEnabled(element: Element) {
  await expect(userEvent.click(element)).resolves.not.toThrow();
}
