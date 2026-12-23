import userEvent from "@testing-library/user-event";

import {
  getRouteRequestBodies,
  setupAdhocQueryMetadataEndpoint,
  setupCardDataset,
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCardQueryMetadataEndpoint,
  setupDatabaseEndpoints,
} from "__support__/server-mocks";
import {
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { SdkQuestion } from "embedding-sdk-bundle/components/public/SdkQuestion";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  OpaqueDatasetQuery,
  TestColumnSpec,
  TestExpressionSpec,
  TestLiteralSpec,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockDataset,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

const DATABASE = createSampleDatabase({ auto_run_queries: true });

const TOTAL_FILTER = "Total is greater than 50";
const COUNT_FILTER = "Count is greater than 5";

const FIVE: TestLiteralSpec = { type: "literal", value: 5 };
const FIFTY: TestLiteralSpec = { type: "literal", value: 50 };
const QUANTITY: TestColumnSpec = { type: "column", name: "QUANTITY" };
const SUBTOTAL_PLUS_THREE: TestExpressionSpec = {
  type: "operator",
  operator: "+",
  args: [
    { type: "column", name: "SUBTOTAL" },
    { type: "literal", value: 3 },
  ],
};

interface SetupOpts {
  totalFilterValue?: TestExpressionSpec;
  countFilterValue?: TestExpressionSpec;
}

const createTwoStageCard = ({
  totalFilterValue = FIFTY,
  countFilterValue = FIVE,
}: SetupOpts) =>
  createMockCard({
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [{ type: "column", name: "TOTAL" }, totalFilterValue],
            },
          ],
          aggregations: [{ type: "operator", operator: "count" }],
          breakouts: [QUANTITY],
        },
        {
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [{ type: "column", name: "count" }, countFilterValue],
            },
          ],
        },
      ],
    }),
  });

const setup = async (opts: SetupOpts = {}) => {
  const { state } = setupSdkState();
  const card = createTwoStageCard(opts);
  const dataset = createMockDataset();
  const queryMetadata = createMockCardQueryMetadata({
    databases: [DATABASE],
    tables: DATABASE.tables,
  });

  setupDatabaseEndpoints(DATABASE);
  setupCardEndpoints(card);
  setupCardQueryEndpoints(card, dataset);
  setupCardQueryMetadataEndpoint(card, queryMetadata);
  setupAdhocQueryMetadataEndpoint(queryMetadata);
  setupCardDataset({ dataset });

  renderWithSDKProviders(
    <SdkQuestion questionId={card.id}>
      <SdkQuestion.FilterDropdown />
      <SdkQuestion.Filter />
      <SdkQuestion.QuestionVisualization />
    </SdkQuestion>,
    {
      componentProviderProps: { authConfig: createMockSdkConfig() },
      storeInitialState: state,
    },
  );

  await waitForLoaderToBeRemoved();
  await screen.findByText(/^Total is greater than/);
};

/** The filters of each stage in the last query that the SDK ran. */
const getLastRunFilters = async () => {
  await waitFor(() => {
    expect(getRouteRequestBodies("dataset-post")).not.toHaveLength(0);
  });
  const body = getRouteRequestBodies("dataset-post").at(-1);
  // The body of a `POST /api/dataset` request is a dataset query.
  const query = Lib.fromJsQuery(SAMPLE_PROVIDER, body as OpaqueDatasetQuery);

  return Lib.stageIndexes(query).map((stageIndex) =>
    Lib.filters(query, stageIndex).map(
      (filter) => Lib.displayInfo(query, stageIndex, filter).displayName,
    ),
  );
};

const removeFilter = (container: HTMLElement, name: string) => {
  const names = within(container)
    .getAllByText(/is greater than/)
    .map((badge) => badge.textContent);

  return userEvent.click(
    within(container).getAllByTestId("badge-remove-button")[
      names.indexOf(name)
    ],
  );
};

const changeFilterValue = async (value: string) => {
  const input = await screen.findByPlaceholderText("Enter a number");
  await userEvent.clear(input);
  await userEvent.type(input, value);
  await userEvent.click(screen.getByRole("button", { name: "Update filter" }));
};

describe("SDK question filters on a multi-stage query", () => {
  it("should remove a filter of an earlier stage", async () => {
    await setup();

    await removeFilter(document.body, TOTAL_FILTER);

    expect(await getLastRunFilters()).toEqual([[], [COUNT_FILTER]]);
    expect(screen.queryByText(TOTAL_FILTER)).not.toBeInTheDocument();
    expect(screen.getByText(COUNT_FILTER)).toBeInTheDocument();
  });

  it("should update a filter of an earlier stage", async () => {
    await setup();

    await userEvent.click(screen.getByText(TOTAL_FILTER));
    await changeFilterValue("70");

    expect(await getLastRunFilters()).toEqual([
      ["Total is greater than 70"],
      [COUNT_FILTER],
    ]);
  });

  it("should remove a filter of an earlier stage in the dropdown", async () => {
    await setup();

    await userEvent.click(screen.getByTestId("filter-dropdown-button"));
    await removeFilter(await screen.findByRole("dialog"), TOTAL_FILTER);

    expect(await getLastRunFilters()).toEqual([[], [COUNT_FILTER]]);
  });

  it("should update a filter of an earlier stage in the dropdown", async () => {
    await setup();

    await userEvent.click(screen.getByTestId("filter-dropdown-button"));
    await userEvent.click(
      within(await screen.findByRole("dialog")).getByText(TOTAL_FILTER),
    );
    await changeFilterValue("70");

    expect(await getLastRunFilters()).toEqual([
      ["Total is greater than 70"],
      [COUNT_FILTER],
    ]);
  });

  it("should update a custom expression filter of an earlier stage", async () => {
    await setup({ totalFilterValue: SUBTOTAL_PLUS_THREE });

    await userEvent.click(
      screen.getByText("Total is greater than Subtotal + 3"),
    );
    const editor = await screen.findByTestId("custom-expression-query-editor");
    await waitFor(() => expect(editor).toHaveProperty("readOnly", false));
    await userEvent.clear(editor);
    await userEvent.type(editor, "[[Total] > [[Subtotal] + 7");
    await userEvent.tab();

    const updateButton = screen.getByRole("button", { name: "Update" });
    await waitFor(() => expect(updateButton).toBeEnabled());
    await userEvent.click(updateButton);

    expect(await getLastRunFilters()).toEqual([
      ["Total is greater than Subtotal + 7"],
      [COUNT_FILTER],
    ]);
  });

  it("should remove a filter of the last stage", async () => {
    await setup();

    await removeFilter(document.body, COUNT_FILTER);

    expect((await getLastRunFilters()).flat()).toEqual([TOTAL_FILTER]);
    expect(screen.queryByText(COUNT_FILTER)).not.toBeInTheDocument();
  });

  it("should update a filter of the last stage", async () => {
    await setup();

    await userEvent.click(screen.getByText(COUNT_FILTER));
    await changeFilterValue("7");

    expect(await getLastRunFilters()).toEqual([
      [TOTAL_FILTER],
      ["Count is greater than 7"],
    ]);
  });

  it("should mark the column of a last-stage filter as selected", async () => {
    await setup({ countFilterValue: QUANTITY });

    await userEvent.click(screen.getByText("Count is greater than Quantity"));
    await userEvent.click(await screen.findByText("Custom Expression"));

    expect(
      await screen.findByRole("option", { name: "Count" }),
    ).toHaveAttribute("aria-selected", "true");
  });

  it("should add a new filter to the last stage", async () => {
    await setup();

    await userEvent.click(screen.getByText("Add another filter"));
    await userEvent.click(await screen.findByText("Count"));
    await userEvent.type(await screen.findByPlaceholderText("Min"), "7");
    await userEvent.type(screen.getByPlaceholderText("Max"), "9");
    await userEvent.click(screen.getByRole("button", { name: "Add filter" }));

    expect(await getLastRunFilters()).toEqual([
      [TOTAL_FILTER],
      [COUNT_FILTER, "Count is between 7 and 9"],
    ]);
  });
});
