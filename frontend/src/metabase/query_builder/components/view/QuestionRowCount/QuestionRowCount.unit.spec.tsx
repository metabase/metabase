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
  HARD_AGGREGATED_ROW_LIMIT,
  HARD_ROW_LIMIT,
} from "metabase-lib/v1/queries/utils";
import type {
  Card,
  DatabaseSettings,
  Dataset,
  Settings,
  UnsavedCard,
} from "metabase-types/api";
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
  databaseSettings?: DatabaseSettings;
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
  databaseSettings,
}: SetupOpts) {
  const databases = [createSampleDatabase({ settings: databaseSettings })];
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
      settings: createMockSettingsState(settings),
      entities: createMockEntitiesState({
        databases: isReadOnly ? [] : databases,
        questions: "id" in card ? [card] : [],
      }),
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

function getAggregatedDatasetQuery({
  hasFinalStage = false,
}: { hasFinalStage?: boolean } = {}) {
  return Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
        },
        ...(hasFinalStage ? [{ limit: 5 }] : []),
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

  describe("configured row limits (metabase#65638)", () => {
    const openPopover = async (rowCount: HTMLElement) => {
      await userEvent.click(rowCount);
      return screen.findByPlaceholderText("Pick a limit");
    };

    const expectMaximum = async (rowCount: HTMLElement, maximum: number) => {
      const input = await openPopover(rowCount);
      expect(
        screen.getByRole("radio", {
          name: `Show maximum (first ${formatNumber(maximum)})`,
        }),
      ).toBeInTheDocument();
      return input;
    };

    it("offers the configured limit as the maximum and the default value", async () => {
      const { rowCount } = await setup({
        question: createAdHocStructuredCard(),
        settings: { "unaggregated-query-row-limit": 2200 },
      });

      const input = await expectMaximum(rowCount, 2200);
      expect(input).toHaveDisplayValue("2200");
    });

    it("uses the limit for aggregated queries when the query is aggregated", async () => {
      const { rowCount } = await setup({
        question: createAdHocStructuredCard({
          dataset_query: getAggregatedDatasetQuery(),
        }),
        settings: {
          "aggregated-query-row-limit": 5000,
          "unaggregated-query-row-limit": 500,
        },
      });

      await expectMaximum(rowCount, 5000);
    });

    it("treats a query as aggregated when an earlier stage is", async () => {
      const { rowCount } = await setup({
        question: createAdHocStructuredCard({
          dataset_query: getAggregatedDatasetQuery({ hasFinalStage: true }),
        }),
        settings: { "aggregated-query-row-limit": 5000 },
      });

      await expectMaximum(rowCount, 5000);
    });

    it("falls back to the backend default for aggregated queries", async () => {
      const { rowCount } = await setup({
        question: createAdHocStructuredCard({
          dataset_query: getAggregatedDatasetQuery(),
        }),
      });

      await expectMaximum(rowCount, HARD_AGGREGATED_ROW_LIMIT);
    });

    it("prefers the limit set on the database", async () => {
      const { rowCount } = await setup({
        question: createAdHocStructuredCard(),
        settings: { "unaggregated-query-row-limit": 2200 },
        databaseSettings: { "unaggregated-query-row-limit": 300 },
      });

      await expectMaximum(rowCount, 300);
    });

    it("caps the unaggregated limit at the aggregated one, as the backend does", async () => {
      const { rowCount } = await setup({
        question: createAdHocStructuredCard(),
        settings: {
          "aggregated-query-row-limit": 1000,
          "unaggregated-query-row-limit": 5000,
        },
      });

      await expectMaximum(rowCount, 1000);
    });

    it("does not apply a value above the maximum", async () => {
      const { rowCount } = await setup({
        question: createAdHocStructuredCard({
          dataset_query: getDatasetQueryWithLimit(25),
        }),
        isResultDirty: true,
        settings: { "unaggregated-query-row-limit": 100 },
      });

      const input = await openPopover(rowCount);
      await userEvent.clear(input);
      await userEvent.type(input, "101{Enter}");

      expect(screen.getByRole("alert")).toHaveTextContent(
        "The maximum is 100 rows",
      );
      expect(input).toBeInTheDocument();

      // dismissing the popover keeps the current limit too
      await userEvent.click(rowCount);
      await waitFor(() => {
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      });
      expect(rowCount).toHaveTextContent("Show 25 rows");
    });

    it("applies a value equal to the maximum", async () => {
      const { rowCount } = await setup({
        question: createAdHocStructuredCard(),
        settings: { "unaggregated-query-row-limit": 100 },
      });

      const input = await openPopover(rowCount);
      await userEvent.clear(input);
      await userEvent.type(input, "100{Enter}");

      await waitFor(() => {
        expect(rowCount).toHaveTextContent("Show 100 rows");
      });
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    });

    it.each([
      { row_count: 2200, message: "Showing first 2,200 rows" },
      { row_count: HARD_ROW_LIMIT, message: "Showing 2,000 rows" },
    ])(
      "shows '$message' for a native result with $row_count rows",
      async ({ row_count, message }) => {
        const { rowCount } = await setup({
          question: createAdHocNativeCard(),
          result: createMockDataset({ row_count }),
          settings: { "unaggregated-query-row-limit": 2200 },
        });

        expect(rowCount).toHaveTextContent(message);
      },
    );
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
