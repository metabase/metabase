import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";
import type { Card, Table } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { createRequiredFilterDatabase } from "./test-utils";

import {
  getRequiredColumnName,
  getRequiredFilterState,
  isLockedRequiredFilter,
} from ".";

type SetupOpts = {
  ordersOpts?: Partial<Table>;
  savedCard?: Partial<Card>;
};

function setup({ ordersOpts, savedCard }: SetupOpts = {}) {
  const database = createRequiredFilterDatabase(ordersOpts);
  const metadata = createMockMetadata({ databases: [database] });
  const provider = Lib.metadataProvider(database.id, metadata);
  const table = checkNotNull(Lib.tableOrCardMetadata(provider, ORDERS_ID));
  const query = Lib.queryFromTableOrCardMetadata(provider, table);
  const card = createMockCard({
    dataset_query: Lib.toJsQuery(query),
    ...savedCard,
  });
  const originalQuestion = new Question(card, metadata);
  const newQuestion = new Question(
    { ...card, id: undefined, original_card_id: undefined },
    metadata,
  ).setQuery(query);
  return { query, newQuestion, originalQuestion };
}

describe("getRequiredFilterState", () => {
  it("finds the violation of a new question with no filter", () => {
    const { query, newQuestion } = setup();
    const { isEnforced, violation } = getRequiredFilterState(newQuestion, null);
    expect(isEnforced).toBe(true);
    expect(violation && getRequiredColumnName(query, violation)).toBe(
      "Created At",
    );
  });

  it("locks the default filter and not the default segment", () => {
    const { query, newQuestion } = setup();
    const { query: defaulted } = Lib.applyNewQueryDefaults(query);
    const state = getRequiredFilterState(newQuestion.setQuery(defaulted), null);
    const locks = Lib.filters(defaulted, 0).map((filter) =>
      isLockedRequiredFilter(state, defaulted, 0, filter),
    );
    expect(state.violation).toBeNull();
    expect(locks).toEqual([false, true]);
  });

  it("does not apply to an edit of a question that predates the rule", () => {
    const { query, originalQuestion } = setup({
      savedCard: { created_at: "2026-12-01T00:00:00Z" },
    });
    const edit = originalQuestion.setQuery(Lib.limit(query, 0, 10));
    expect(getRequiredFilterState(edit, originalQuestion)).toEqual({
      isEnforced: false,
      violation: null,
    });
  });

  it("applies to an edit of a question created after the rule", () => {
    const { query, originalQuestion } = setup({
      savedCard: { created_at: "2026-12-12T00:00:00Z" },
    });
    const edit = originalQuestion.setQuery(Lib.limit(query, 0, 10));
    expect(getRequiredFilterState(edit, originalQuestion).violation).not.toBe(
      null,
    );
  });

  it("does not block a saved question that runs as stored", () => {
    const { originalQuestion } = setup({
      savedCard: { created_at: "2026-12-12T00:00:00Z" },
    });
    expect(getRequiredFilterState(originalQuestion, originalQuestion)).toEqual({
      isEnforced: true,
      violation: null,
    });
  });

  it("finds nothing on a Table with no rule", () => {
    const { newQuestion } = setup({
      ordersOpts: {
        required_filter_field_id: null,
        required_filter_default: null,
        required_filter_set_at: null,
      },
    });
    expect(getRequiredFilterState(newQuestion, null).violation).toBeNull();
  });
});
