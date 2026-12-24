import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import { createMockMetadataFromState } from "__support__/metadata";
import {
  setupAdhocQueryMetadataEndpoint,
  setupCardDataset,
} from "__support__/server-mocks/dataset";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { createMockEntitiesState } from "metabase/metadata-store";
import {
  BEFORE_RULE,
  createRequiredFilterDatabase,
} from "metabase/querying/required-filter/test-utils";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Card, Database } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import type { QueryEditorUiState } from "../../types";

import { QueryEditor, type QueryEditorProps } from "./QueryEditor";

const TEST_CARD = createMockCard({
  dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  }),
});

const TEST_CARD_WITH_AGGREGATION = createMockCard({
  dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        aggregations: [{ type: "operator", operator: "count", args: [] }],
      },
    ],
  }),
});

function TestableQueryEditor({
  query,
  uiOptions,
  onChangeQuery = () => {},
}: Pick<QueryEditorProps, "query" | "uiOptions"> &
  Partial<Pick<QueryEditorProps, "onChangeQuery">>) {
  const [uiState, setUiState] = useState<QueryEditorUiState>({
    lastRunResult: null,
    lastRunQuery: null,
    selectionRange: [],
    modalSnippet: null,
    modalType: null,
    sidebarType: null,
  });

  return (
    <QueryEditor
      query={query}
      uiState={uiState}
      uiOptions={uiOptions}
      onChangeQuery={onChangeQuery}
      onChangeUiState={setUiState}
      parametersList={null}
      templateTagsSidebar={() => null}
    />
  );
}

interface SetupOpts {
  card?: Card;
  db?: Database;
  uiOptions?: QueryEditorProps["uiOptions"];
  /** Applies the required filter rule, as an edit of this saved card, or of no card when null. */
  requiredFilterOriginalCard?: Card | null;
}

const setup = ({
  card = TEST_CARD,
  db = createSampleDatabase(),
  uiOptions: baseUiOptions,
  requiredFilterOriginalCard,
}: SetupOpts) => {
  const storeInitialState = createMockState({
    entities: createMockEntitiesState({
      databases: [db],
      questions: [card],
    }),
  });
  const metadata = createMockMetadataFromState(storeInitialState);
  const queryForCard = (card: Card) => {
    const question = new Question(card, metadata);
    return question.query();
  };
  const uiOptions =
    requiredFilterOriginalCard === undefined
      ? baseUiOptions
      : {
          ...baseUiOptions,
          requiredFilter: {
            originalQuestion: requiredFilterOriginalCard
              ? new Question(requiredFilterOriginalCard, metadata)
              : null,
          },
        };

  setupAdhocQueryMetadataEndpoint(createMockCardQueryMetadata({}));
  setupCardDataset({});

  const onChangeQuery = jest.fn<void, [Lib.Query]>((nextQuery) => {
    rerender(
      <TestableQueryEditor
        query={nextQuery}
        uiOptions={uiOptions}
        onChangeQuery={onChangeQuery}
      />,
    );
  });

  const { rerender } = renderWithProviders(
    <TestableQueryEditor
      query={queryForCard(card)}
      uiOptions={uiOptions}
      onChangeQuery={onChangeQuery}
    />,
    {
      storeInitialState,
    },
  );

  return {
    onChangeQuery,
    rerenderWithCard(card: Card) {
      rerender(
        <TestableQueryEditor
          query={queryForCard(card)}
          uiOptions={uiOptions}
          onChangeQuery={onChangeQuery}
        />,
      );
    },
  };
};

describe("QueryEditor", () => {
  describe("refresh button", () => {
    it("does not show a refresh button in initial state", async () => {
      setup({});

      expect(
        screen.queryByRole("button", { name: "Refresh" }),
      ).not.toBeInTheDocument();
    });
    it("does not show a refresh button if read only", async () => {
      setup({ uiOptions: { readOnly: true } });
      await userEvent.click(await screen.findByTestId("run-button"));

      expect(
        screen.queryByRole("button", { name: "Refresh" }),
      ).not.toBeInTheDocument();
    });
    it("does not show a refresh button if run button hidden", async () => {
      setup({ uiOptions: { hideRunButton: true } });
      await userEvent.click(await screen.findByTestId("run-button"));

      expect(
        screen.queryByRole("button", { name: "Refresh" }),
      ).not.toBeInTheDocument();
    });
    it("shows a refresh button once fetched", async () => {
      setup({});
      await userEvent.click(await screen.findByTestId("run-button"));

      expect(
        await screen.findByRole("button", {
          name: "Refresh",
        }),
      ).toBeInTheDocument();
    });
    it("does not show a refresh button if dirty", async () => {
      const { rerenderWithCard } = setup({});
      await userEvent.click(await screen.findByTestId("run-button"));
      rerenderWithCard(TEST_CARD_WITH_AGGREGATION); // dirty the result
      expect(
        screen.queryByRole("button", { name: "Refresh" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("required filter", () => {
    it("asks for the required filter where the editor applies the rule", async () => {
      setup({
        db: createRequiredFilterDatabase(),
        requiredFilterOriginalCard: null,
      });

      expect(
        await screen.findByText("Add a filter on Created At (required)"),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Created At" }),
      ).toBeInTheDocument();
      expect(screen.getByText(/to run this query/)).toHaveTextContent(
        "Add a filter on Created At to run this query",
      );
      await userEvent.click(screen.getByTestId("run-button"));
      expect(
        fetchMock.callHistory.calls("path:/api/dataset", { method: "POST" }),
      ).toHaveLength(0);
    });

    it("runs a dirty edit of a question that predates the rule with no prompt, and sends its id", async () => {
      const savedCard = { ...TEST_CARD, id: 42, created_at: BEFORE_RULE };
      const editedCard = {
        ...TEST_CARD_WITH_AGGREGATION,
        id: 42,
        created_at: BEFORE_RULE,
      };
      setup({
        card: editedCard,
        db: createRequiredFilterDatabase(),
        requiredFilterOriginalCard: savedCard,
      });

      await userEvent.click(await screen.findByTestId("run-button"));

      expect(
        screen.queryByText("Add a filter on Created At (required)"),
      ).not.toBeInTheDocument();
      const [call] = fetchMock.callHistory.calls("path:/api/dataset", {
        method: "POST",
      });
      expect(new URL(call.url).searchParams.get("question-id")).toBe(
        String(savedCard.id),
      );
    });

    it("sends no question id when a new question runs", async () => {
      setup({ requiredFilterOriginalCard: null });

      await userEvent.click(await screen.findByTestId("run-button"));

      const [call] = fetchMock.callHistory.calls("path:/api/dataset", {
        method: "POST",
      });
      expect(new URL(call.url).search).toBe("");
    });

    it("does not ask for the required filter where the editor does not apply the rule", async () => {
      setup({ db: createRequiredFilterDatabase() });

      expect(await screen.findByText("Orders")).toBeInTheDocument();
      expect(
        screen.queryByText("Add a filter on Created At (required)"),
      ).not.toBeInTheDocument();
    });

    it("adds the required filter from the empty state column trigger without auto-running", async () => {
      const { onChangeQuery } = setup({
        db: createRequiredFilterDatabase(),
        requiredFilterOriginalCard: null,
      });

      const trigger = await screen.findByRole("button", { name: "Created At" });
      await userEvent.click(trigger);
      await userEvent.click(await screen.findByText("Today"));

      expect(onChangeQuery).toHaveBeenCalledTimes(1);
      const [nextQuery] = onChangeQuery.mock.calls[0];
      expect(Lib.requiredFilterViolation(nextQuery)).toBeNull();
      const [stageFilter] = Lib.filters(nextQuery, 0);
      expect(Lib.displayInfo(nextQuery, 0, stageFilter).displayName).toBe(
        "Created At is today",
      );
      expect(
        screen.queryByRole("button", { name: "Created At" }),
      ).not.toBeInTheDocument();
      expect(
        fetchMock.callHistory.calls("path:/api/dataset", { method: "POST" }),
      ).toHaveLength(0);
    });

    it("renders plain text with no trigger in read-only mode", async () => {
      setup({
        db: createRequiredFilterDatabase(),
        requiredFilterOriginalCard: null,
        uiOptions: { readOnly: true },
      });

      expect(
        await screen.findByText("Add a filter on Created At to run this query"),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Created At" }),
      ).not.toBeInTheDocument();
    });
  });
});
