import type { QuestionHistorySnapshot } from "metabase/redux/store";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Card, UnsavedCard } from "metabase-types/api";
import {
  createMockCard,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  getCardToRestore,
  isSameHistoryCard,
  isSameQuestionSnapshot,
} from "./question-history";

const ORDERS_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  }),
);

const ORDERS_LIMIT_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID }, limit: 10 }],
  }),
);

function createNativeQuery(sql: string) {
  return Lib.toJsQuery(
    Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query: sql }),
  );
}

type CreateSnapshotOpts = Partial<Omit<QuestionHistorySnapshot, "card">> & {
  card: Card | UnsavedCard;
};

function createSnapshot({
  card,
  parameterValues = {},
  summaryGeneratedExpressions = [],
}: CreateSnapshotOpts): QuestionHistorySnapshot {
  return { card, parameterValues, summaryGeneratedExpressions };
}

describe("isSameHistoryCard", () => {
  it("treats cards with the same query, display and settings as the same", () => {
    const card = createMockUnsavedCard({ dataset_query: ORDERS_QUERY });
    expect(isSameHistoryCard(card, { ...card, name: "Other name" })).toBe(true);
  });

  it("finds a change of the query, the display or the settings", () => {
    const card = createMockUnsavedCard({ dataset_query: ORDERS_QUERY });
    expect(
      isSameHistoryCard(card, { ...card, dataset_query: ORDERS_LIMIT_QUERY }),
    ).toBe(false);
    expect(isSameHistoryCard(card, { ...card, display: "bar" })).toBe(false);
    expect(
      isSameHistoryCard(card, {
        ...card,
        visualization_settings: { "table.pivot": true },
      }),
    ).toBe(false);
  });

  it("treats a saved and an ad hoc card as different", () => {
    const card = createMockCard({ id: 1, dataset_query: ORDERS_QUERY });
    const adHocCard = createMockUnsavedCard({
      dataset_query: ORDERS_QUERY,
      display: card.display,
      visualization_settings: card.visualization_settings,
    });
    expect(isSameHistoryCard(card, adHocCard)).toBe(false);
  });
});

describe("isSameQuestionSnapshot", () => {
  it("finds a change of a SQL variable value", () => {
    const card = createMockUnsavedCard({ dataset_query: ORDERS_QUERY });
    expect(
      isSameQuestionSnapshot(
        createSnapshot({ card, parameterValues: { tag: "Gizmo" } }),
        createSnapshot({ card, parameterValues: { tag: "Widget" } }),
      ),
    ).toBe(false);
  });
});

describe("getCardToRestore", () => {
  it("restores the latest saved version of an unchanged saved question", () => {
    const savedCard = createMockCard({ id: 1, dataset_query: ORDERS_QUERY });
    const renamedCard = { ...savedCard, name: "Renamed" };
    const snapshot = createSnapshot({ card: savedCard });

    expect(
      getCardToRestore({
        snapshot,
        current: createSnapshot({ card: renamedCard }),
        originalCard: renamedCard,
        areBothNative: false,
      }),
    ).toEqual(renamedCard);
  });

  it("restores a changed saved question as it was in the step", () => {
    const savedCard = createMockCard({ id: 1, dataset_query: ORDERS_QUERY });
    const changedCard = {
      ...savedCard,
      visualization_settings: { "table.pivot": true },
    };

    expect(
      getCardToRestore({
        snapshot: createSnapshot({ card: changedCard }),
        current: createSnapshot({ card: savedCard }),
        originalCard: savedCard,
        areBothNative: false,
      }),
    ).toEqual(changedCard);
  });

  it("keeps the fields that change without an undo step from the current saved card", () => {
    const savedCard = createMockCard({ id: 1, dataset_query: ORDERS_QUERY });
    const stepCard = { ...savedCard, display: "bar" as const };
    const currentCard = { ...savedCard, persisted: true, archived: true };

    expect(
      getCardToRestore({
        snapshot: createSnapshot({ card: stepCard }),
        current: createSnapshot({ card: currentCard }),
        originalCard: savedCard,
        areBothNative: false,
      }),
    ).toEqual({ ...currentCard, display: "bar" });
  });

  it("restores another saved card as it was in the step", () => {
    const stepCard = createMockCard({
      id: 1,
      dataset_query: ORDERS_QUERY,
      persisted: false,
    });
    const currentCard = createMockCard({
      id: 2,
      dataset_query: ORDERS_QUERY,
      persisted: true,
    });

    expect(
      getCardToRestore({
        snapshot: createSnapshot({ card: stepCard }),
        current: createSnapshot({ card: currentCard }),
        originalCard: currentCard,
        areBothNative: false,
      }),
    ).toEqual(stepCard);
  });

  it("keeps the current SQL of a native question", () => {
    const snapshotCard = createMockUnsavedCard({
      dataset_query: createNativeQuery("SELECT 1"),
      display: "bar",
    });
    const currentCard = createMockUnsavedCard({
      dataset_query: createNativeQuery("SELECT 2"),
    });

    expect(
      getCardToRestore({
        snapshot: createSnapshot({ card: snapshotCard }),
        current: createSnapshot({ card: currentCard }),
        originalCard: null,
        areBothNative: true,
      }),
    ).toEqual({ ...snapshotCard, dataset_query: currentCard.dataset_query });
  });

  it("restores the query of a step that changes between a native and a notebook question", () => {
    const snapshotCard = createMockUnsavedCard({ dataset_query: ORDERS_QUERY });
    const currentCard = createMockUnsavedCard({
      dataset_query: createNativeQuery("SELECT 2"),
    });

    expect(
      getCardToRestore({
        snapshot: createSnapshot({ card: snapshotCard }),
        current: createSnapshot({ card: currentCard }),
        originalCard: null,
        areBothNative: false,
      }),
    ).toBe(snapshotCard);
  });
});
