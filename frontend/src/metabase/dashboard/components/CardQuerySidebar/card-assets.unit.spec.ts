import type { Card, DashboardCard } from "metabase-types/api";
import {
  createMockCard,
  createMockDashboardCard,
} from "metabase-types/api/mocks";

import {
  LINKED_CARD_IDS_SETTING,
  ORIGINAL_TITLE_SETTING,
  ORIGIN_QUESTIONS_SETTING,
  SPLIT_COUNTS_SETTING,
  getTitleSettings,
} from "./actions";
import { getCardAssets } from "./card-assets";

const TABLE_ID = 7;

/** A question that calculates one saved metric or measure, as the API returns it. */
function createBuiltCard(
  id: number,
  clause: [type: "metric" | "measure" | "count", options: object, id?: number],
): Card {
  return {
    ...createMockCard({ id, name: `Card ${id}` }),
    // only the API's JSON, which the type keeps opaque, can be written by hand
    dataset_query: {
      "lib/type": "mbql/query",
      database: 1,
      stages: [{ "source-table": TABLE_ID, aggregation: [clause] }],
    } as unknown as Card["dataset_query"],
  };
}

function setup(
  cards: Card[],
  settings: DashboardCard["visualization_settings"] = {
    [SPLIT_COUNTS_SETTING]: cards.map(() => 0),
  },
) {
  const [card, ...series] = cards;
  return getCardAssets(
    createMockDashboardCard({
      card,
      card_id: card.id,
      series,
      visualization_settings: settings,
    }),
  );
}

describe("getCardAssets", () => {
  it("lists the question, the metric and the measure combined on a card", () => {
    const assets = setup(
      [
        createBuiltCard(1, ["count", {}]),
        createBuiltCard(2, ["metric", {}, 20]),
        createBuiltCard(3, ["measure", {}, 30]),
      ],
      {
        [SPLIT_COUNTS_SETTING]: [0, 0, 0],
        [ORIGIN_QUESTIONS_SETTING]: [{ id: 10, name: "Orders" }, null, null],
      },
    );
    expect(assets).toEqual([
      { kind: "question", id: 10, name: "Orders" },
      { kind: "metric", id: 20, name: "Card 2" },
      { kind: "measure", id: 30, tableId: TABLE_ID, name: "Card 3" },
    ]);
  });

  it("lists a question that became several series once", () => {
    const origin = { id: 10, name: "Orders" };
    const assets = setup(
      [createBuiltCard(1, ["count", {}]), createBuiltCard(2, ["count", {}])],
      {
        [SPLIT_COUNTS_SETTING]: [0, 0],
        [ORIGIN_QUESTIONS_SETTING]: [origin, origin],
      },
    );
    expect(assets).toEqual([{ kind: "question", ...origin }]);
  });

  it("opens a card with one question as the card shows it", () => {
    const assets = setup([createBuiltCard(1, ["count", {}])], {
      [SPLIT_COUNTS_SETTING]: [0],
      [ORIGIN_QUESTIONS_SETTING]: [{ id: 10, name: "Orders" }],
    });
    expect(assets).toMatchObject([{ kind: "own-question", name: "Card 1" }]);
  });

  it("takes a metric on its own for the metric", () => {
    const metric = createMockCard({ id: 5, name: "Revenue", type: "metric" });
    expect(setup([metric], {})).toEqual([
      { kind: "metric", id: 5, name: "Revenue" },
    ]);
  });

  it("takes a saved question that uses a metric for the question", () => {
    const question = createBuiltCard(1, ["metric", {}, 20]);
    expect(setup([question], {})).toMatchObject([{ kind: "own-question" }]);
    const linked = setup([question, createBuiltCard(2, ["metric", {}, 21])], {
      [SPLIT_COUNTS_SETTING]: [0, 0],
      [LINKED_CARD_IDS_SETTING]: [1],
    });
    expect(linked).toMatchObject([
      { kind: "own-question", name: "Card 1" },
      { kind: "metric", id: 21 },
    ]);
  });

  it("lists a dashboard question that became several series once, by its title", () => {
    const origin = { id: 1, name: "Orders" };
    const assets = setup(
      [createBuiltCard(1, ["count", {}]), createBuiltCard(2, ["count", {}])],
      {
        [SPLIT_COUNTS_SETTING]: [0, 0],
        [ORIGIN_QUESTIONS_SETTING]: [origin, origin],
      },
    );
    expect(assets).toMatchObject([{ kind: "own-question", name: "Orders" }]);
  });
});

describe("getTitleSettings", () => {
  const question = createMockCard({ id: 10, name: "Orders by month" });
  // only what the title depends on matters here
  const series = {
    kind: "built",
    cardId: -1,
    restoredFromCardId: 10,
  } as Parameters<typeof getTitleSettings>[1];
  const kept = {
    "card.title": "Orders by month",
    [ORIGINAL_TITLE_SETTING]: "Orders by month",
  };
  const createDashcard = (
    settings: DashboardCard["visualization_settings"],
    card = question,
  ) =>
    createMockDashboardCard({
      card,
      card_id: card.id,
      visualization_settings: settings,
    });

  it("keeps the title of the saved question the card was", () => {
    expect(getTitleSettings(createDashcard({}), series)).toEqual(kept);
  });

  it("keeps it on later changes, and drops it when that series is gone", () => {
    const dashcard = createDashcard({ ...kept, [SPLIT_COUNTS_SETTING]: [0] });
    expect(getTitleSettings(dashcard, series)).toEqual(kept);
    // as above
    const other = {
      kind: "built",
      cardId: -2,
    } as Parameters<typeof getTitleSettings>[1];
    expect(getTitleSettings(dashcard, other)).toEqual({});
  });

  it("never replaces a title typed by hand", () => {
    const dashcard = createDashcard({ ...kept, "card.title": "My title" });
    expect(getTitleSettings(dashcard, series)).toEqual({
      "card.title": "My title",
    });
  });
});
