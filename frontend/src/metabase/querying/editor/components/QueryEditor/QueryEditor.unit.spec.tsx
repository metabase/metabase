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
}: Pick<QueryEditorProps, "query" | "uiOptions">) {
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
      onChangeQuery={() => {}}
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

  const { rerender } = renderWithProviders(
    <TestableQueryEditor query={queryForCard(card)} uiOptions={uiOptions} />,
    {
      storeInitialState,
    },
  );

  return {
    rerenderWithCard(card: Card) {
      rerender(
        <TestableQueryEditor
          query={queryForCard(card)}
          uiOptions={uiOptions}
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
      await userEvent.click(screen.getByTestId("run-button"));
      expect(
        fetchMock.callHistory.calls("path:/api/dataset", { method: "POST" }),
      ).toHaveLength(0);
    });

    it("runs an edit of a question that predates the rule with no prompt, and sends its id", async () => {
      const savedCard = { ...TEST_CARD, id: 42, created_at: BEFORE_RULE };
      setup({
        card: savedCard,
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
  });
});
