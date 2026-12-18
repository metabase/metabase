import fetchMock from "fetch-mock";

import { screen } from "__support__/ui";
import {
  AFTER_RULE,
  BEFORE_RULE,
  createRequiredFilterDatabase,
} from "metabase/querying/required-filter/test-utils";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { createMockUnsavedCard } from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  SAMPLE_DB_ID,
} from "metabase-types/api/mocks/presets";

import { TEST_STRUCTURED_CARD, setup } from "./test-utils";

registerVisualizations();

const getDatasetCalls = () =>
  fetchMock.callHistory.calls("path:/api/dataset", { method: "POST" });

describe("QueryBuilder > required filter", () => {
  it("opens a Table that needs a value with no run, and says why", async () => {
    await setup({
      card: null,
      database: createRequiredFilterDatabase({ required_filter_default: null }),
      initialRoute: `/question#?db=${SAMPLE_DB_ID}&table=${ORDERS_ID}`,
    });

    expect(
      await screen.findByText(
        "Add a filter on Created At to run this question",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText(/To run your code/)).not.toBeInTheDocument();
    expect(getDatasetCalls()).toHaveLength(0);
  });

  it("sends the id of a question that predates the rule as question-id when an edit of it runs", async () => {
    const savedCard = {
      ...TEST_STRUCTURED_CARD,
      created_at: BEFORE_RULE,
    };
    const editedCard = createMockUnsavedCard({
      original_card_id: TEST_STRUCTURED_CARD.id,
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: ORDERS_ID }, limit: 2 }],
        }),
      ),
    });
    await setup({
      card: editedCard,
      additionalCards: [savedCard],
      database: createRequiredFilterDatabase(),
    });

    const [call] = getDatasetCalls();
    expect(new URL(call.url).searchParams.get("question-id")).toBe(
      String(TEST_STRUCTURED_CARD.id),
    );
  });

  it("sends no question-id when an edit of a question created after the rule runs", async () => {
    const savedCard = { ...TEST_STRUCTURED_CARD, created_at: AFTER_RULE };
    const editedCard = createMockUnsavedCard({
      original_card_id: TEST_STRUCTURED_CARD.id,
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              filters: [
                {
                  type: "operator",
                  operator: ">",
                  args: [
                    { type: "column", fieldId: ORDERS.CREATED_AT },
                    { type: "literal", value: "2024-01-01" },
                  ],
                },
              ],
              limit: 2,
            },
          ],
        }),
      ),
    });
    await setup({
      card: editedCard,
      additionalCards: [savedCard],
      database: createRequiredFilterDatabase(),
    });

    const [call] = getDatasetCalls();
    expect(new URL(call.url).searchParams.has("question-id")).toBe(false);
  });

  it("sends no question-id when a new question runs", async () => {
    await setup({
      card: null,
      initialRoute: `/question#?db=${SAMPLE_DB_ID}&table=${ORDERS_ID}`,
    });

    const [call] = getDatasetCalls();
    expect(new URL(call.url).search).toBe("");
  });
});
