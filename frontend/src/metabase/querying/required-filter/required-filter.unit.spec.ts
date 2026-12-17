import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";
import type { Card, Table } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { RULE_SET_AT, createRequiredFilterDatabase } from "./test-utils";

import {
  getPreExistingQuestionId,
  getRequiredColumnName,
  getRequiredFilterState,
  isLockedRequiredFilter,
  withRequiredFilterDefault,
} from ".";

const DAY_MS = 24 * 60 * 60 * 1000;
const BEFORE_RULE = new Date(Date.parse(RULE_SET_AT) - DAY_MS).toISOString();
const AFTER_RULE = new Date(Date.parse(RULE_SET_AT) + DAY_MS).toISOString();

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

  it("does not lock the required filter in an edit of a question that predates the rule", () => {
    const { query, originalQuestion } = setup({
      savedCard: { created_at: BEFORE_RULE },
    });
    const { query: defaulted } = Lib.applyNewQueryDefaults(query);
    const filter = checkNotNull(
      Lib.filters(defaulted, 0).find((filter) =>
        Lib.isRequiredFilterClause(defaulted, 0, filter),
      ),
    );
    const state = getRequiredFilterState(
      originalQuestion.setQuery(defaulted),
      originalQuestion,
    );
    expect(isLockedRequiredFilter(state, defaulted, 0, filter)).toBe(false);
  });

  it("does not apply to an edit of a question that predates the rule", () => {
    const { query, originalQuestion } = setup({
      savedCard: { created_at: BEFORE_RULE },
    });
    const edit = originalQuestion.setQuery(Lib.limit(query, 0, 10));
    expect(getRequiredFilterState(edit, originalQuestion)).toEqual({
      isEnforced: false,
      violation: null,
    });
  });

  it("applies to an edit of a question created after the rule", () => {
    const { query, originalQuestion } = setup({
      savedCard: { created_at: AFTER_RULE },
    });
    const edit = originalQuestion.setQuery(Lib.limit(query, 0, 10));
    expect(getRequiredFilterState(edit, originalQuestion).violation).not.toBe(
      null,
    );
  });

  it("does not block a saved question that runs as stored", () => {
    const { originalQuestion } = setup({
      savedCard: { created_at: AFTER_RULE },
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

describe("withRequiredFilterDefault", () => {
  it("adds the default filter, and no default segment", () => {
    const { query } = setup();
    const result = withRequiredFilterDefault(query);
    expect(result).toMatchObject({
      type: "query",
      defaultFilterName: "Created At is in the previous 30 days",
    });
    expect(
      result.type === "query" && Lib.filters(result.query, 0),
    ).toHaveLength(1);
  });

  it("needs a value when the rule has no default value", () => {
    const { query } = setup({ ordersOpts: { required_filter_default: null } });
    const result = withRequiredFilterDefault(query);
    expect(result).toMatchObject({ type: "needs-value", query });
    expect(
      result.type === "needs-value" &&
        getRequiredColumnName(query, result.violation),
    ).toBe("Created At");
  });

  it("returns the query as given on a Table with no rule", () => {
    const { query } = setup({
      ordersOpts: {
        required_filter_field_id: null,
        required_filter_default: null,
        required_filter_set_at: null,
      },
    });
    expect(withRequiredFilterDefault(query)).toEqual({
      type: "query",
      query,
      defaultFilterName: null,
    });
  });
});

describe("getPreExistingQuestionId", () => {
  it("is the id of a question that predates the rule", () => {
    const { originalQuestion } = setup({
      savedCard: { id: 1, created_at: BEFORE_RULE },
    });
    expect(getPreExistingQuestionId(originalQuestion)).toBe(1);
  });

  it("is undefined for a question created after the rule", () => {
    const { originalQuestion } = setup({
      savedCard: { id: 1, created_at: AFTER_RULE },
    });
    expect(getPreExistingQuestionId(originalQuestion)).toBeUndefined();
  });

  it("is undefined on a Table with no rule", () => {
    const { originalQuestion } = setup({
      ordersOpts: {
        required_filter_field_id: null,
        required_filter_default: null,
        required_filter_set_at: null,
      },
      savedCard: { id: 1, created_at: BEFORE_RULE },
    });
    expect(getPreExistingQuestionId(originalQuestion)).toBeUndefined();
  });
});
