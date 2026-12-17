import userEvent from "@testing-library/user-event";

import {
  setupAlertsEndpoints,
  setupCardEndpoints,
  setupCardQueriesEndpoint,
  setupCardQueryMetadataEndpoint,
  setupCollectionByIdEndpoint,
  setupDatabaseEndpoints,
} from "__support__/server-mocks";
import {
  setupAdhocQueryMetadataEndpoint,
  setupCardDataset,
} from "__support__/server-mocks/dataset";
import {
  mockGetBoundingClientRect,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import { useSdkQuestionContext } from "embedding-sdk-bundle/components/private/SdkQuestion/context";
import { SdkQuestionDefaultView } from "embedding-sdk-bundle/components/private/SdkQuestionDefaultView";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Card } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockParameter,
  createMockUser,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { SdkQuestion } from "./SdkQuestion";

const QUERY_ERROR_STATUS = 500;
const QUERY_ERROR_TITLE = "We're experiencing server issues";
const DRILL_LIMIT = 5;

// The parameter change only runs the query when the database auto-runs.
const TEST_DB = createSampleDatabase({ auto_run_queries: true });

const TEST_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [createMockColumn({ display_name: "Test Column" })],
    rows: [["Test Row"]],
  }),
});

const SQL_QUERY = Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
  query: "select category from products where category = {{category}}",
  templateTags: { category: { type: "text" } },
});

const SQL_CARD = createMockCard({
  name: "SQL Question",
  display: "table",
  dataset_query: Lib.toJsQuery(SQL_QUERY),
  parameters: Lib.templateTags(SQL_QUERY).map((tag) =>
    createMockParameter({
      id: tag.id,
      name: "Category",
      slug: tag.name,
      type: "string/=",
      target: ["variable", ["template-tag", tag.name]],
    }),
  ),
});

const GUI_CARD = createMockCard({
  name: "GUI Question",
  dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
});

function QuestionWithDrillTrigger() {
  const { question, navigateToNewCard } = useSdkQuestionContext();

  const drillToLimitedQuery = () => {
    if (!question) {
      return;
    }

    navigateToNewCard?.({
      nextCard: question
        .setQuery(Lib.limit(question.query(), -1, DRILL_LIMIT))
        .card(),
      previousCard: question.card(),
    });
  };

  return (
    <div>
      <button onClick={drillToLimitedQuery}>Trigger Drill</button>
      <SdkQuestion.SqlParametersList />
      <SdkQuestionDefaultView />
    </div>
  );
}

interface SetupOpts {
  card: Card;
}

const setup = async ({ card }: SetupOpts) => {
  const { state } = setupSdkState({ currentUser: createMockUser() });
  const metadata = createMockCardQueryMetadata({ databases: [TEST_DB] });
  let shouldCardQueriesFail = false;

  setupCardEndpoints(card);
  setupCardQueryMetadataEndpoint(card, metadata);
  setupAdhocQueryMetadataEndpoint(metadata);
  setupAlertsEndpoints(card, []);
  setupDatabaseEndpoints(TEST_DB);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: 1 })],
  });
  setupCardQueriesEndpoint(() =>
    shouldCardQueriesFail ? QUERY_ERROR_STATUS : TEST_DATASET,
  );
  // The drill changes the query, so it runs as an ad-hoc query.
  setupCardDataset({ status: QUERY_ERROR_STATUS });

  renderWithSDKProviders(
    <SdkQuestion questionId={card.id}>
      <QuestionWithDrillTrigger />
    </SdkQuestion>,
    {
      componentProviderProps: { authConfig: createMockSdkConfig() },
      storeInitialState: state,
    },
  );

  await waitForLoaderToBeRemoved();
  expect(await screen.findByText("Test Row")).toBeInTheDocument();

  return {
    failNextCardQueries: () => {
      shouldCardQueriesFail = true;
    },
  };
};

describe("SdkQuestion query errors after the first load", () => {
  beforeAll(() => {
    mockGetBoundingClientRect();
  });

  it("shows the query error when a SQL parameter change fails", async () => {
    const { failNextCardQueries } = await setup({ card: SQL_CARD });
    failNextCardQueries();

    await userEvent.type(
      screen.getByPlaceholderText("Category"),
      "Widget{enter}",
    );

    expect(await screen.findByText(QUERY_ERROR_TITLE)).toBeInTheDocument();
    expect(screen.queryByText("Test Row")).not.toBeInTheDocument();
  });

  it("shows the query error when a drill query fails", async () => {
    await setup({ card: GUI_CARD });

    await userEvent.click(screen.getByText("Trigger Drill"));

    expect(await screen.findByText(QUERY_ERROR_TITLE)).toBeInTheDocument();
    expect(screen.queryByText("Test Row")).not.toBeInTheDocument();
  });
});
