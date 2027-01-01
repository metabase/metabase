import userEvent from "@testing-library/user-event";

import { createMockMetadata } from "__support__/metadata";
import {
  setupDatabasesEndpoints,
  setupUnauthorizedDatabasesEndpoints,
} from "__support__/server-mocks";
import {
  createMockQueryBuilderState,
  createMockSettingsState,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import { formatNumber } from "metabase/utils/formatting";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import {
  DEFAULT_AGGREGATED_ROW_LIMIT,
  DEFAULT_PIVOT_MAX_RESULT_ROWS,
  HARD_ROW_LIMIT,
} from "metabase-lib/v1/queries/utils";
import type { Card, Dataset, Settings, UnsavedCard } from "metabase-types/api";
import {
  createMockCard,
  createMockDataset,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { QuestionRowCount } from "./QuestionRowCount";

type SetupOpts = {
  question: Card | UnsavedCard;
  result?: Dataset;
  isResultDirty?: boolean;
  isReadOnly?: boolean;
  settings?: Partial<Settings>;
};

function patchQuestion(question: Question) {
  const query = question.query();
  const { isNative } = Lib.queryDisplayInfo(question.query());
  if (!isNative) {
    const [sampleColumn] = Lib.orderableColumns(query, 0);
    const nextQuery = Lib.orderBy(query, 0, sampleColumn);
    return question.setQuery(nextQuery);
  } else {
    return question.setQuery(
      Lib.withNativeQuery(query, "SELECT * FROM __ORDERS__"),
    );
  }
}

async function setup({
  question: card,
  result = createMockDataset(),
  isResultDirty = false,
  isReadOnly = false,
  settings,
}: SetupOpts) {
  const databases = [createSampleDatabase()];
  const metadata = createMockMetadata({
    databases,
    questions: "id" in card ? [card] : [],
  });
  const question = new Question(card, metadata);

  if (isReadOnly) {
    setupUnauthorizedDatabasesEndpoints(databases);
  } else {
    setupDatabasesEndpoints(databases);
  }

  const lastRunQuestion = isResultDirty ? patchQuestion(question) : question;
  const lastRunDatasetQuery = lastRunQuestion.datasetQuery();

  result.json_query = lastRunDatasetQuery;

  const state = createMockQueryBuilderState({
    card: question.card(),
    lastRunCard: lastRunQuestion.card(),
    queryResults: [result],
  });

  renderWithProviders(<QuestionRowCount />, {
    storeInitialState: {
      qb: state,
      entities: createMockEntitiesState({
        databases: isReadOnly ? [] : databases,
        questions: "id" in card ? [card] : [],
      }),
      ...(settings ? { settings: createMockSettingsState(settings) } : {}),
    },
  });

  const rowCount = await screen.findByLabelText("Row count");

  return { rowCount };
}

function getDatasetQueryWithLimit(limit?: number) {
  return Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID }, limit }],
    }),
  );
}

function getAggregatedDatasetQuery() {
  return Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count" }],
        },
      ],
    }),
  );
}

function createAdHocStructuredCard(opts?: Partial<UnsavedCard>) {
  return createMockUnsavedCard({
    dataset_query: getDatasetQueryWithLimit(),
    ...opts,
  });
}

function createSavedStructuredCard(opts?: Partial<Card>) {
  return createMockCard({
    dataset_query: getDatasetQueryWithLimit(),
    ...opts,
  });
}

function createAdHocNativeCard(opts?: Partial<UnsavedCard>) {
  return createMockUnsavedCard({
    dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "select * from orders",
    }),
    ...opts,
  });
}

function createSavedNativeCard(opts?: Partial<Card>) {
  return createMockCard({
    query_type: "native",
    dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "select * from orders",
    }),
    ...opts,
  });
}

describe("QuestionRowCount", () => {
  describe("structured query", () => {
    [
      { getCard: createAdHocStructuredCard, type: "ad-hoc" },
      { getCard: createSavedStructuredCard, type: "saved" },
    ].forEach(({ getCard, type }) => {
      describe(type, () => {
        it("shows real row count when limit isn't set", async () => {
          const { rowCount } = await setup({
            question: getCard(),
            result: createMockDataset({ row_count: 80 }),
          });
          expect(rowCount).toHaveTextContent("Showing 80 rows");
        });

        it("shows real row count when results are not dirty", async () => {
          const { rowCount } = await setup({
            question: getCard({ dataset_query: getDatasetQueryWithLimit(25) }),
            result: createMockDataset({ row_count: 80 }),
            isResultDirty: false,
          });
          expect(rowCount).toHaveTextContent("Showing 80 rows");
        });

        it("shows applied limit if results are dirty", async () => {
          const { rowCount } = await setup({
            question: getCard({ dataset_query: getDatasetQueryWithLimit(25) }),
            result: createMockDataset(),
            isResultDirty: true,
          });

          expect(rowCount).toHaveTextContent("Show 25 rows");
        });

        it("shows real row count when limit is above the hard limit", async () => {
          const { rowCount } = await setup({
            question: getCard({
              dataset_query: getDatasetQueryWithLimit(HARD_ROW_LIMIT + 1),
            }),
            result: createMockDataset({ row_count: 321 }),
          });

          expect(rowCount).toHaveTextContent("Showing 321 rows");
        });

        it("renders the limit input and focuses it when selecting the custom option", async () => {
          await setup({ question: getCard() });

          await userEvent.click(await screen.findByLabelText("Row count"));

          // The input is always rendered, defaulting to the hard row limit
          const input = await screen.findByPlaceholderText("Pick a limit");
          expect(input).toHaveDisplayValue("2000");
          expect(input).not.toHaveFocus();

          await userEvent.click(
            await screen.findByRole("radio", { name: /Set custom limit/i }),
          );

          expect(input).toHaveFocus();
        });

        it("activates the custom option when focusing the input", async () => {
          await setup({ question: getCard() });

          await userEvent.click(await screen.findByLabelText("Row count"));

          const customRadio = await screen.findByRole("radio", {
            name: /Set custom limit/i,
          });
          expect(customRadio).not.toBeChecked();

          await userEvent.click(
            await screen.findByPlaceholderText("Pick a limit"),
          );

          expect(customRadio).toBeChecked();
        });

        it("allows setting a limit with Enter", async () => {
          const { rowCount } = await setup({ question: getCard() });

          await userEvent.click(rowCount);
          await userEvent.click(
            await screen.findByRole("radio", { name: /Set custom limit/i }),
          );
          const input = await screen.findByPlaceholderText("Pick a limit");
          fireEvent.change(input, { target: { value: "25" } });
          fireEvent.keyDown(input, { key: "Enter" });

          await waitFor(() => {
            expect(rowCount).toHaveTextContent("Show 25 rows");
          });
          expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
        });

        it("applies the typed value when the popover is dismissed (metabase#71276)", async () => {
          const { rowCount } = await setup({ question: getCard() });

          await userEvent.click(rowCount);
          await userEvent.click(
            await screen.findByRole("radio", { name: /Set custom limit/i }),
          );
          const input = await screen.findByPlaceholderText("Pick a limit");
          fireEvent.change(input, { target: { value: "25" } });

          // dismiss the popover without pressing Enter
          await userEvent.click(rowCount);

          await waitFor(() => {
            expect(rowCount).toHaveTextContent("Show 25 rows");
          });
          expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
        });

        it("discards the typed value when dismissed with Escape", async () => {
          const { rowCount } = await setup({ question: getCard() });

          await userEvent.click(rowCount);
          await userEvent.click(
            await screen.findByRole("radio", { name: /Set custom limit/i }),
          );
          const input = await screen.findByPlaceholderText("Pick a limit");
          fireEvent.change(input, { target: { value: "25" } });

          fireEvent.keyDown(input, { key: "Escape" });

          await waitFor(() => {
            expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
          });
          expect(rowCount).not.toHaveTextContent("Show 25 rows");
        });

        it("discards an updated value when dismissed with Escape", async () => {
          const { rowCount } = await setup({
            question: getCard({ dataset_query: getDatasetQueryWithLimit(25) }),
          });

          await userEvent.click(rowCount);
          const input = await screen.findByDisplayValue("25");
          fireEvent.change(input, { target: { value: "400" } });

          fireEvent.keyDown(input, { key: "Escape" });

          await waitFor(() => {
            expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
          });
          expect(rowCount).not.toHaveTextContent("Show 400 rows");
        });

        it("allows updating a limit", async () => {
          const { rowCount } = await setup({
            question: getCard({ dataset_query: getDatasetQueryWithLimit(25) }),
          });

          await userEvent.click(rowCount);
          const input = await screen.findByDisplayValue("25");
          fireEvent.change(input, { target: { value: "400" } });
          fireEvent.keyDown(input, { key: "Enter" });

          await waitFor(() => {
            expect(rowCount).toHaveTextContent("Show 400 rows");
          });
        });

        it("allows resetting a limit", async () => {
          const { rowCount } = await setup({
            question: getCard({ dataset_query: getDatasetQueryWithLimit(25) }),
          });

          await userEvent.click(rowCount);
          await userEvent.click(
            await screen.findByRole("radio", { name: /Show maximum/i }),
          );
          // the reset is committed when the popover is dismissed
          await userEvent.click(rowCount);

          await waitFor(() =>
            expect(rowCount).toHaveTextContent(
              `Showing first ${formatNumber(HARD_ROW_LIMIT)} rows`,
            ),
          );
        });

        it("discards a reset to maximum when dismissed with Escape", async () => {
          const { rowCount } = await setup({
            question: getCard({ dataset_query: getDatasetQueryWithLimit(25) }),
            result: createMockDataset(),
            isResultDirty: true,
          });

          await userEvent.click(rowCount);
          const maximumRadio = await screen.findByRole("radio", {
            name: /Show maximum/i,
          });
          await userEvent.click(maximumRadio);
          fireEvent.keyDown(maximumRadio, { key: "Escape" });

          await waitFor(() => {
            expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
          });
          // the limit stays at 25 instead of being reset to the maximum
          expect(rowCount).toHaveTextContent("Show 25 rows");
        });

        it("doesn't allow managing limit if query is read-only", async () => {
          const { rowCount } = await setup({
            question: getCard(),
            isReadOnly: true,
          });

          expect(
            screen.queryByRole("button", { name: "Row count" }),
          ).not.toBeInTheDocument();

          await userEvent.click(rowCount);

          expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
        });
      });
    });
  });

  describe("aggregated query", () => {
    it("shows the aggregated maximum in the limit popover", async () => {
      await setup({
        question: createAdHocStructuredCard({
          dataset_query: getAggregatedDatasetQuery(),
        }),
      });

      await userEvent.click(await screen.findByLabelText("Row count"));

      expect(
        await screen.findByRole("radio", {
          name: `Show maximum (first ${formatNumber(DEFAULT_AGGREGATED_ROW_LIMIT)})`,
        }),
      ).toBeInTheDocument();
      expect(
        await screen.findByPlaceholderText("Pick a limit"),
      ).toHaveDisplayValue(String(DEFAULT_AGGREGATED_ROW_LIMIT));
    });

    it("uses a custom aggregated-query-row-limit setting for the maximum label", async () => {
      const aggregatedQueryRowLimit = 7500;
      await setup({
        question: createAdHocStructuredCard({
          dataset_query: getAggregatedDatasetQuery(),
        }),
        settings: { "aggregated-query-row-limit": aggregatedQueryRowLimit },
      });

      await userEvent.click(await screen.findByLabelText("Row count"));

      expect(
        await screen.findByRole("radio", {
          name: `Show maximum (first ${formatNumber(aggregatedQueryRowLimit)})`,
        }),
      ).toBeInTheDocument();
    });
  });

  describe("pivot query", () => {
    it("shows the pivot maximum in the limit popover", async () => {
      await setup({
        question: createAdHocStructuredCard({ display: "pivot" }),
      });

      await userEvent.click(await screen.findByLabelText("Row count"));

      expect(
        await screen.findByRole("radio", {
          name: `Show maximum (first ${formatNumber(DEFAULT_PIVOT_MAX_RESULT_ROWS)})`,
        }),
      ).toBeInTheDocument();
      expect(
        await screen.findByPlaceholderText("Pick a limit"),
      ).toHaveDisplayValue(String(DEFAULT_PIVOT_MAX_RESULT_ROWS));
    });

    it("uses a custom pivot-max-result-rows setting for the maximum label", async () => {
      const pivotMaxResultRows = 50000;
      await setup({
        question: createAdHocStructuredCard({ display: "pivot" }),
        settings: { "pivot-max-result-rows": pivotMaxResultRows },
      });

      await userEvent.click(await screen.findByLabelText("Row count"));

      expect(
        await screen.findByRole("radio", {
          name: `Show maximum (first ${formatNumber(pivotMaxResultRows)})`,
        }),
      ).toBeInTheDocument();
      expect(
        await screen.findByPlaceholderText("Pick a limit"),
      ).toHaveDisplayValue(String(pivotMaxResultRows));
    });

    it("keeps the table maximum when pivot-max-result-rows is customized", async () => {
      await setup({
        question: createAdHocStructuredCard(),
        settings: { "pivot-max-result-rows": 50000 },
      });

      await userEvent.click(await screen.findByLabelText("Row count"));

      expect(
        await screen.findByRole("radio", {
          name: `Show maximum (first ${formatNumber(HARD_ROW_LIMIT)})`,
        }),
      ).toBeInTheDocument();
    });

    it("shows the pivot maximum after resetting a dirty pivot query", async () => {
      const { rowCount } = await setup({
        question: createAdHocStructuredCard({
          display: "pivot",
          dataset_query: getDatasetQueryWithLimit(25),
        }),
        result: createMockDataset(),
        isResultDirty: true,
      });

      await userEvent.click(rowCount);
      await userEvent.click(
        await screen.findByRole("radio", { name: /Show maximum/i }),
      );
      await userEvent.click(rowCount);

      await waitFor(() =>
        expect(rowCount).toHaveTextContent(
          `Showing first ${formatNumber(DEFAULT_PIVOT_MAX_RESULT_ROWS)} rows`,
        ),
      );
    });
  });

  describe("native query", () => {
    [
      { getCard: createAdHocNativeCard, type: "ad-hoc" },
      { getCard: createSavedNativeCard, type: "saved" },
    ].forEach(({ getCard, type }) => {
      describe(type, () => {
        it("doesn't show anything when results are dirty", async () => {
          const { rowCount } = await setup({
            question: getCard(),
            isResultDirty: true,
          });
          expect(rowCount).toBeEmptyDOMElement();
        });

        it("shows the real row count", async () => {
          const result = createMockDataset({ row_count: 744 });
          const { rowCount } = await setup({ question: getCard(), result });

          expect(rowCount).toHaveTextContent("Showing 744 rows");
        });

        it("shows the hard limit", async () => {
          const result = createMockDataset({ row_count: HARD_ROW_LIMIT });
          const { rowCount } = await setup({ question: getCard(), result });

          expect(rowCount).toHaveTextContent(
            `Showing first ${formatNumber(HARD_ROW_LIMIT)} rows`,
          );
        });

        it("shows the real row count when limit isn't applied by the query itself", async () => {
          const result = createMockDataset({
            row_count: 70,
            data: { rows_truncated: 1000 },
          });
          const { rowCount } = await setup({ question: getCard(), result });

          expect(rowCount).toHaveTextContent("Showing first 70 rows");
        });

        it("doesn't allow managing limit", async () => {
          const { rowCount } = await setup({
            question: getCard(),
            isReadOnly: true,
          });

          expect(
            screen.queryByRole("button", { name: "Row count" }),
          ).not.toBeInTheDocument();

          await userEvent.click(rowCount);

          expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
        });
      });
    });
  });
});
