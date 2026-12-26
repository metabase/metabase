import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupDatabaseEndpoints,
  setupTableEndpoints,
  setupUserRecipientsEndpoint,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { dayjs } from "metabase/dayjs";
import type { SearchModel, SearchResult } from "metabase-types/api";
import {
  createMockCollection,
  createMockDatabase,
  createMockSearchResult,
  createMockTable,
  createMockUser,
} from "metabase-types/api/mocks";

import { InfoText } from "./InfoText";

const MOCK_COLLECTION = createMockCollection({
  id: 1,
  name: "Collection Name",
});
const MOCK_TABLE = createMockTable({ id: 1, display_name: "Table Name" });
const MOCK_DATABASE = createMockDatabase({ id: 1, name: "Database Name" });
const MOCK_USER = createMockUser();
const MOCK_OTHER_USER = createMockUser({
  id: 2,
  first_name: "John",
  last_name: "Cena",
  common_name: "John Cena",
});

const CREATED_AT_TIME = "2022-01-01T00:00:00.000Z";
const LAST_EDITED_TIME = "2023-01-01T00:00:00.000Z";
const formatDuration = (timestamp: string) => dayjs(timestamp).fromNow();

const CREATED_AT_DURATION = formatDuration(CREATED_AT_TIME);
const LAST_EDITED_DURATION = formatDuration(LAST_EDITED_TIME);

const createSearchResult = ({
  model,
  ...resultProps
}: {
  model: SearchModel;
} & Partial<SearchResult>) =>
  createMockSearchResult({
    collection: MOCK_COLLECTION,
    database_id: MOCK_DATABASE.id,
    created_at: CREATED_AT_TIME,
    creator_common_name: MOCK_USER.common_name,
    creator_id: MOCK_USER.id,
    last_edited_at: LAST_EDITED_TIME,
    last_editor_common_name: MOCK_OTHER_USER.common_name,
    last_editor_id: MOCK_OTHER_USER.id,
    model,
    ...resultProps,
  });

async function setup({
  model = "card",
  isCompact = false,
  resultProps = {},
}: {
  model?: SearchModel;
  isCompact?: boolean;
  resultProps?: Partial<SearchResult>;
} = {}) {
  setupTableEndpoints(MOCK_TABLE);
  setupDatabaseEndpoints(MOCK_DATABASE);
  setupUsersEndpoints([MOCK_USER, MOCK_OTHER_USER]);
  setupCollectionByIdEndpoint({
    collections: [MOCK_COLLECTION],
  });
  setupUserRecipientsEndpoint({ users: [MOCK_USER, MOCK_OTHER_USER] });

  const wrappedResult: SearchResult = createSearchResult({
    model,
    ...resultProps,
  });

  renderWithProviders(
    <InfoText result={wrappedResult} isCompact={isCompact} />,
  );

  await waitFor(() =>
    expect(
      screen.queryByTestId("info-text-asset-link-loading-text"),
    ).not.toBeInTheDocument(),
  );

  // await waitforAssetLinkLoadingTextToBeRemoved()
  await waitForLoadingTextToBeRemoved();
}

describe("InfoText", () => {
  describe("showing relevant information for each model type", () => {
    it("shows collection info for a question", async () => {
      await setup({
        model: "card",
      });

      const collectionLink = screen.getByText("Collection Name");
      expect(collectionLink).toBeInTheDocument();
      expect(collectionLink).toHaveAttribute(
        "href",
        `/collection/${MOCK_COLLECTION.id}-collection-name`,
      );

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION}`,
      );
    });

    it("shows a link to the dashboard for a dashboard question", async () => {
      await setup({
        model: "card",
        resultProps: {
          dashboard: {
            id: 5,
            name: "Orders in a dashboard",
            moderation_status: null,
          },
        },
      });

      expect(
        screen.getByRole("link", { name: /Orders in a dashboard/ }),
      ).toHaveAttribute("href", "/dashboard/5-orders-in-a-dashboard");
      expect(screen.queryByText("Collection Name")).not.toBeInTheDocument();
    });

    it("shows collection info for a collection", async () => {
      await setup({
        model: "collection",
      });
      const collectionElement = screen.getByText("Collection");
      expect(collectionElement).toBeInTheDocument();

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION}`,
      );
    });

    it("shows Database for databases", async () => {
      await setup({
        model: "database",
      });
      expect(screen.getByText("Database")).toBeInTheDocument();
      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION}`,
      );
    });

    it("shows Data app for data apps", async () => {
      await setup({
        model: "data-app",
      });
      expect(screen.getByText("Data app")).toBeInTheDocument();
    });

    it("shows segment's table name", async () => {
      await setup({
        model: "segment",
      });

      const tableLink = screen.getByText(MOCK_TABLE.display_name);
      expect(tableLink).toHaveAttribute(
        "href",
        `/table/${MOCK_TABLE.id}-table-name`,
      );

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION}`,
      );
    });

    it("shows table's collection when the table is in a collection", async () => {
      await setup({
        model: "table",
      });

      const collectionLink = screen.getByText("Collection Name");
      expect(collectionLink).toBeInTheDocument();
      expect(collectionLink).toHaveAttribute(
        "href",
        `/collection/${MOCK_COLLECTION.id}-collection-name`,
      );
    });

    it("shows table's schema when the table is not in a collection", async () => {
      await setup({
        model: "table",
        resultProps: {
          collection: createMockCollection({ id: undefined, name: undefined }),
        },
      });

      const databaseLink = screen.getByText("Database Name");
      expect(databaseLink).toBeInTheDocument();
      expect(databaseLink).toHaveAttribute(
        "href",
        `/browse/databases/${MOCK_DATABASE.id}-database-name`,
      );

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION}`,
      );
    });

    it("shows dashboard's collection", async () => {
      await setup({
        model: "dashboard",
      });

      const collectionLink = screen.getByText("Collection Name");
      expect(collectionLink).toBeInTheDocument();
      expect(collectionLink).toHaveAttribute(
        "href",
        `/collection/${MOCK_COLLECTION.id}-collection-name`,
      );

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION}`,
      );
    });
  });

  describe("showing last_edited_by vs created_by", () => {
    it("should show last_edited_by when available", async () => {
      await setup();

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION} by ${MOCK_OTHER_USER.common_name}`,
      );
    });

    it("should list users to name the last editor", async () => {
      await setup();

      expect(
        fetchMock.callHistory.calls("path:/api/user/recipients"),
      ).toHaveLength(1);
    });

    it("should show 'you' as the last editor when the current user last edited the item", async () => {
      await setup({
        resultProps: {
          last_editor_id: MOCK_USER.id,
          last_editor_common_name: MOCK_USER.common_name,
          creator_id: MOCK_OTHER_USER.id,
          creator_common_name: MOCK_OTHER_USER.common_name,
        },
      });

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION} by you`,
      );
    });

    it("should show created_by when last_edited_at is not available", async () => {
      await setup({
        resultProps: {
          last_edited_at: null,
          last_editor_id: null,
          created_at: null,
        },
      });

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Created by you`,
      );
    });

    it("should not show user when neither last_edited_by and created_by are available", async () => {
      await setup({
        resultProps: {
          last_editor_id: null,
          last_edited_at: null,
          creator_id: null,
        },
      });

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Created ${CREATED_AT_DURATION}`,
      );
    });

    it("should not show user when last_edited_by isn't available but last_edited_at is", async () => {
      await setup({
        resultProps: {
          last_editor_id: null,
          creator_id: null,
        },
      });

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION}`,
      );
    });

    it("should list users only when the result names one", async () => {
      await setup({
        resultProps: {
          last_editor_id: null,
          creator_id: null,
        },
      });

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION}`,
      );
      expect(
        fetchMock.callHistory.calls("path:/api/user/recipients"),
      ).toHaveLength(0);
    });
  });

  describe("showing last_edited_at vs created_at", () => {
    it("should show last_edited_at time when available", async () => {
      await setup({
        resultProps: {
          last_editor_id: null,
        },
      });

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Updated ${LAST_EDITED_DURATION}`,
      );
    });

    it("should show created time when last_edited_at is not available", async () => {
      await setup({
        resultProps: {
          last_edited_at: null,
          last_editor_id: null,
          creator_id: null,
        },
      });

      expect(screen.getByTestId("revision-history-text")).toHaveTextContent(
        `Created ${CREATED_AT_DURATION}`,
      );
    });

    it("should not show timestamp if neither last_edited_at or created_at is available", async () => {
      await setup({
        resultProps: {
          last_edited_at: null,
          last_editor_id: null,
          created_at: null,
          creator_id: null,
        },
      });

      expect(screen.queryByText("•")).not.toBeInTheDocument();
      expect(
        screen.queryByTestId("revision-history-text"),
      ).not.toBeInTheDocument();
    });
  });
});

async function waitForLoadingTextToBeRemoved() {
  await waitFor(() => {
    expect(
      screen.queryByTestId("info-text-asset-link-loading-text"),
    ).not.toBeInTheDocument();
  });

  await waitFor(() => {
    expect(
      screen.queryByTestId("last-edited-info-loading-text"),
    ).not.toBeInTheDocument();
  });
}
