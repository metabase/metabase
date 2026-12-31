import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";
import type { Card, DatabaseFeature, Table } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";
import { ORDERS_ID, PEOPLE_ID } from "metabase-types/api/mocks/presets";

import {
  AFTER_RULE,
  BEFORE_RULE,
  createPreExistingRequiredFilterQuestion,
  createRequiredFilterDatabase,
  createRequiredFilterFixture,
} from "./test-utils";

import {
  getPreExistingQuestionId,
  getRequiredColumnName,
  getRequiredFilterState,
  getRequiredFilterStoredCardId,
  getSaveRequiredFilterViolation,
  isLockedRequiredFilter,
  withRequiredFilterDefault,
} from ".";

type SetupOpts = {
  ordersOpts?: Partial<Table>;
  savedCard?: Partial<Card>;
  databaseFeatures?: DatabaseFeature[];
};

function setup({ ordersOpts, savedCard, databaseFeatures }: SetupOpts = {}) {
  const baseDatabase = createRequiredFilterDatabase(ordersOpts);
  const database = databaseFeatures
    ? { ...baseDatabase, features: databaseFeatures }
    : baseDatabase;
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

  it("does not block a visual-only edit of a saved question when withoutNameAndId strips its id", () => {
    const { originalQuestion } = setup({
      savedCard: { created_at: AFTER_RULE },
    });
    const visualEdit = originalQuestion.withoutNameAndId().setDisplay("bar");
    expect(getRequiredFilterState(visualEdit, originalQuestion)).toEqual({
      isEnforced: true,
      violation: null,
    });
  });

  it("blocks an id-less pivot switch on an unfiltered post-rule copy, while keeping already-saved pivots and saves allowed", () => {
    const { originalQuestion } = setup({
      savedCard: { created_at: AFTER_RULE, can_write: true },
    });
    const pivotSwitch = originalQuestion.withoutNameAndId().setDisplay("pivot");
    expect(
      getRequiredFilterState(pivotSwitch, originalQuestion).violation,
    ).not.toBeNull();
    expect(
      getSaveRequiredFilterViolation({
        question: pivotSwitch,
        originalQuestion,
      }),
    ).toBeNull();

    const savedPivot = originalQuestion.setDisplay("pivot");
    expect(getRequiredFilterState(savedPivot, savedPivot)).toEqual({
      isEnforced: true,
      violation: null,
    });
  });
});

describe("getRequiredFilterStoredCardId", () => {
  it("returns the saved card id only for an unchanged non-pivot visual edit that would otherwise violate an enforced rule", () => {
    const { query, originalQuestion } = setup({
      savedCard: { id: 42, created_at: AFTER_RULE },
    });
    const visualEdit = originalQuestion.withoutNameAndId().setDisplay("bar");
    expect(
      getRequiredFilterStoredCardId({ question: visualEdit, originalQuestion }),
    ).toBe(42);

    const pivotEdit = originalQuestion.withoutNameAndId().setDisplay("pivot");
    expect(
      getRequiredFilterStoredCardId({ question: pivotEdit, originalQuestion }),
    ).toBeUndefined();

    const savedPivot = originalQuestion.setDisplay("pivot");
    const barFromSavedPivot = savedPivot.withoutNameAndId().setDisplay("bar");
    expect(
      getRequiredFilterStoredCardId({
        question: barFromSavedPivot,
        originalQuestion: savedPivot,
      }),
    ).toBeUndefined();
    expect(
      getRequiredFilterState(barFromSavedPivot, savedPivot).violation,
    ).not.toBeNull();

    const { originalQuestion: savedPivotWithoutPivotFeatures } = setup({
      savedCard: { id: 42, display: "pivot", created_at: AFTER_RULE },
      databaseFeatures: ["basic-aggregations"],
    });
    expect(
      getRequiredFilterStoredCardId({
        question: savedPivotWithoutPivotFeatures
          .withoutNameAndId()
          .setDisplay("bar"),
        originalQuestion: savedPivotWithoutPivotFeatures,
      }),
    ).toBeUndefined();

    const dirtyEdit = originalQuestion
      .withoutNameAndId()
      .setQuery(Lib.limit(query, 0, 10));
    expect(
      getRequiredFilterStoredCardId({ question: dirtyEdit, originalQuestion }),
    ).toBeUndefined();

    const { originalQuestion: preExisting } = setup({
      savedCard: { id: 42, created_at: BEFORE_RULE },
    });
    expect(
      getRequiredFilterStoredCardId({
        question: preExisting.withoutNameAndId().setDisplay("bar"),
        originalQuestion: preExisting,
      }),
    ).toBeUndefined();

    const { originalQuestion: noRule } = setup({
      ordersOpts: {
        required_filter_field_id: null,
        required_filter_default: null,
        required_filter_set_at: null,
      },
      savedCard: { id: 42, created_at: AFTER_RULE },
    });
    expect(
      getRequiredFilterStoredCardId({
        question: noRule.withoutNameAndId().setDisplay("bar"),
        originalQuestion: noRule,
      }),
    ).toBeUndefined();

    const { defaultedQuery } = createRequiredFilterFixture();
    const { originalQuestion: satisfied } = setup({
      savedCard: {
        id: 42,
        created_at: AFTER_RULE,
        dataset_query: Lib.toJsQuery(defaultedQuery),
      },
    });
    expect(
      getRequiredFilterStoredCardId({
        question: satisfied.withoutNameAndId().setDisplay("bar"),
        originalQuestion: satisfied,
      }),
    ).toBeUndefined();
  });
});

describe("withRequiredFilterDefault", () => {
  it("names the default filter it adds and does not add the default segment", () => {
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

  it("is undefined when an edited pre-existing question changes its source table", () => {
    const { provider, originalQuestion } =
      createPreExistingRequiredFilterQuestion({ card: { id: 1 } });
    const peopleQuery = Lib.queryFromTableOrCardMetadata(
      provider,
      checkNotNull(Lib.tableOrCardMetadata(provider, PEOPLE_ID)),
    );
    const editedOnOtherTable = originalQuestion.setQuery(peopleQuery);

    expect(
      getPreExistingQuestionId(originalQuestion, editedOnOtherTable),
    ).toBeUndefined();
  });
});

describe("getSaveRequiredFilterViolation", () => {
  it("returns null when editing a writable pre-existing unfiltered question", () => {
    const { query, originalQuestion } = setup({
      savedCard: { id: 1, created_at: BEFORE_RULE, can_write: true },
    });
    const edit = originalQuestion.setQuery(Lib.limit(query, 0, 10));
    expect(
      getSaveRequiredFilterViolation({ question: edit, originalQuestion }),
    ).toBeNull();
  });

  it("returns a violation when editing the query of a read-only pre-existing unfiltered question", () => {
    const { query, originalQuestion } = setup({
      savedCard: { id: 1, created_at: BEFORE_RULE, can_write: false },
    });
    const edit = originalQuestion.setQuery(Lib.limit(query, 0, 10));
    const violation = getSaveRequiredFilterViolation({
      question: edit,
      originalQuestion,
    });
    expect(violation && getRequiredColumnName(query, violation)).toBe(
      "Created At",
    );
  });

  it("returns null for a display-only edit of a read-only pre-existing unfiltered question", () => {
    const { originalQuestion } = setup({
      savedCard: { id: 1, created_at: BEFORE_RULE, can_write: false },
    });
    const displayEdit = originalQuestion.setDisplay("bar");
    expect(
      getSaveRequiredFilterViolation({
        question: displayEdit,
        originalQuestion,
      }),
    ).toBeNull();
  });

  it("returns a violation for a new unfiltered question", () => {
    const { query, newQuestion } = setup();
    const violation = getSaveRequiredFilterViolation({
      question: newQuestion,
      originalQuestion: null,
    });
    expect(violation && getRequiredColumnName(query, violation)).toBe(
      "Created At",
    );
  });
});
