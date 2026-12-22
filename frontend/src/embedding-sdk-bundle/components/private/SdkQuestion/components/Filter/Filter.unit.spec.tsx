import userEvent from "@testing-library/user-event";
import type { ReactElement } from "react";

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
import { renderWithSdkQuestionContext } from "embedding-sdk-bundle/components/private/SdkQuestion/test-utils";
import { SdkQuestion } from "embedding-sdk-bundle/components/public/SdkQuestion";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import { createRequiredFilterFixture } from "metabase/querying/required-filter/test-utils";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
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

import { Filter } from "./Filter";
import { FilterBadgeList } from "./FilterBadgeList";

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

const REQUIRED_FILTER_LABEL = "Created At is in the previous 30 days";
const REMOVABLE_FILTER_LABEL = "Total is greater than 10";

function createQuestionWithLockedAndRemovableFilters() {
  const { metadata, defaultedQuery } = createRequiredFilterFixture({
    default_segment_id: null,
  });
  const total = checkNotNull(
    Lib.filterableColumns(defaultedQuery, 0).find(
      (column) => Lib.displayInfo(defaultedQuery, 0, column).name === "TOTAL",
    ),
  );
  const withBothFilters = Lib.filter(
    defaultedQuery,
    0,
    Lib.numberFilterClause({
      operator: ">",
      column: total,
      values: [10],
    }),
  );

  return new Question(
    createMockCard({
      id: undefined,
      dataset_query: Lib.toJsQuery(withBothFilters),
    }),
    metadata,
  );
}

interface FilterLockSetupOpts {
  ui: ReactElement;
}

function setupFilterLock({ ui }: FilterLockSetupOpts) {
  const question = createQuestionWithLockedAndRemovableFilters();
  const updateQuestion = jest.fn<Promise<void>, [Question, { run?: boolean }?]>(
    async () => undefined,
  );

  renderWithSdkQuestionContext(ui, {
    context: {
      question,
      originalId: "new",
      updateQuestion,
      updateAndNormalizeQuestion: updateQuestion,
    },
  });

  return { updateQuestion };
}

describe("SDK Filter required filter locking", () => {
  it.each<{
    name: string;
    ui: ReactElement;
  }>([
    {
      name: "DropdownFilterBadgeList (InteractiveQuestion.Filter)",
      ui: <Filter />,
    },
    {
      name: "FilterBadgeList",
      ui: (
        <FilterBadgeList
          onRemoveItem={(item) => {
            item.onRemoveFilter();
          }}
        />
      ),
    },
  ])(
    "$name hides the remove button on the locked required filter and only removes the removable filter",
    async ({ ui }) => {
      const { updateQuestion } = setupFilterLock({ ui });

      expect(screen.getByText(REQUIRED_FILTER_LABEL)).toBeInTheDocument();
      expect(screen.getByText(REMOVABLE_FILTER_LABEL)).toBeInTheDocument();

      expect(screen.getAllByTestId("badge-remove-button")).toHaveLength(1);
      expect(
        screen.queryByRole("button", {
          name: `Remove ${REQUIRED_FILTER_LABEL}`,
        }),
      ).not.toBeInTheDocument();

      const removeRemovableButton = screen.getByRole("button", {
        name: `Remove ${REMOVABLE_FILTER_LABEL}`,
      });
      await userEvent.click(removeRemovableButton);

      expect(updateQuestion).toHaveBeenCalledTimes(1);
      const [updatedQuestion, options] = updateQuestion.mock.calls[0];
      expect(options).toEqual({ run: true });
      const remainingFilters = Lib.filters(updatedQuestion.query(), 0);
      expect(remainingFilters).toHaveLength(1);
      expect(
        Lib.displayInfo(updatedQuestion.query(), 0, remainingFilters[0])
          .displayName,
      ).toBe(REQUIRED_FILTER_LABEL);
    },
  );
});
