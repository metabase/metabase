import { createMockMetadata } from "__support__/metadata";
import {
  createMockQueryBuilderState,
  createMockQueryBuilderUIControlsState,
  createMockState,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  AFTER_RULE,
  BEFORE_RULE,
  createRequiredFilterDatabase,
} from "metabase/querying/required-filter/test-utils";
import type {
  QueryBuilderState,
  QueryBuilderUIControls,
  Range,
} from "metabase/redux/store";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  Card,
  ColumnNameColumnSplitSetting,
  TableId,
  TestBreakoutSpec,
  TestNativeQuerySpec,
  TestStageWithSourceSpec,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockTableColumnOrderSetting,
  createMockVisualizationSettings,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  getCanRedoQuestionChange,
  getEmbeddedParameterVisibilityGetter,
  getIsResultDirty,
  getIsVisualized,
  getNativeEditorCursorOffset,
  getNativeEditorSelectedText,
  getQuestion,
  getQuestionDetailsTimelineDrawerState,
  getRenderedPreExistingQuestionId,
  getRenderedRequiredFilterStoredCardId,
  getRequiredFilterStoredCardId,
  getShouldShowUnsavedChangesWarning,
  getSubmittableQuestion,
  toMetabotCardBaseline,
} from "./selectors";

registerVisualizations();

function getBaseState({
  uiControls = {},
  ...state
}: Partial<Omit<QueryBuilderState, "uiControls">> & {
  uiControls?: Partial<QueryBuilderUIControls>;
} = {}) {
  return createMockState({
    entities: createMockEntitiesState({
      databases: [createSampleDatabase()],
      questions: state.card != null ? [state.card] : [],
    }),
    qb: createMockQueryBuilderState({
      ...state,
      uiControls: createMockQueryBuilderUIControlsState({
        queryBuilderMode: "view",
        ...uiControls,
      }),
    }),
  });
}

describe("getQuestion", () => {
  it("should be nothing if card data is missing", () => {
    const state = getBaseState({ card: null });
    expect(getQuestion(state)).toBe(undefined);
  });

  it("should return question instance correctly", () => {
    const card = createMockCard({
      id: 5,
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: ORDERS_ID } }],
        }),
      ),
    });

    const question = getQuestion(getBaseState({ card }));

    expect(question).toBeInstanceOf(Question);
    expect(question?._doNotCallSerializableCard()).toEqual(card);
  });

  it("should return composed dataset when dataset is open", () => {
    const card = createMockCard({
      id: 1,
      type: "model",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: ORDERS_ID } }],
        }),
      ),
    });

    const question = getQuestion(getBaseState({ card }));

    expect(question && Lib.primarySourceCardId(question.query())).toBe(1);
  });

  it("should return real dataset when dataset is open in 'dataset' QB mode", () => {
    const card = createMockCard({
      id: 5,
      type: "model",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: ORDERS_ID } }],
        }),
      ),
    });

    const question = getQuestion(
      getBaseState({
        card,
        uiControls: {
          queryBuilderMode: "dataset",
        },
      }),
    );

    expect(question?.card()).toEqual({ ...card, displayIsLocked: true });
  });
});

describe("getIsResultDirty", () => {
  describe("structured query", () => {
    function getCard(query: Lib.Query) {
      return createMockCard({ dataset_query: Lib.toJsQuery(query) });
    }

    function getState(lastRunQuery: Lib.Query, query: Lib.Query) {
      return getBaseState({
        card: getCard(query),
        lastRunCard: getCard(lastRunQuery),
      });
    }

    function createOrdersQuery(
      stage: Omit<TestStageWithSourceSpec, "source"> = {},
    ) {
      return Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: ORDERS_ID }, ...stage }],
      });
    }

    it("should be dirty if the table was changed", () => {
      const state = getState(
        createOrdersQuery(),
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
        }),
      );
      expect(getIsResultDirty(state)).toBe(true);
    });

    it("should be dirty if the fields were changed", () => {
      const state = getState(
        createOrdersQuery({ fields: [{ type: "column", name: "ID" }] }),
        createOrdersQuery({ fields: [{ type: "column", name: "TOTAL" }] }),
      );
      expect(getIsResultDirty(state)).toBe(true);
    });

    it("converts clauses into plain MBQL objects", () => {
      const query = createOrdersQuery({
        aggregations: [{ type: "operator", operator: "count", args: [] }],
        breakouts: [{ type: "column", name: "CREATED_AT" }],
        filters: [
          {
            type: "operator",
            operator: ">",
            args: [
              { type: "column", name: "TOTAL" },
              { type: "literal", value: 20 },
            ],
          },
        ],
        joins: [
          {
            source: { type: "table", id: PRODUCTS_ID },
            strategy: "left-join",
            alias: "Products",
            conditions: [
              {
                operator: "=",
                left: { type: "column", name: "PRODUCT_ID" },
                right: { type: "column", name: "ID" },
              },
            ],
          },
        ],
      });

      const state = getState(query, query);

      expect(getIsResultDirty(state)).toBe(false);
    });

    it("should not be dirty if the fields were reordered", () => {
      const state = getState(
        createOrdersQuery({
          fields: [
            { type: "column", name: "ID" },
            { type: "column", name: "TOTAL" },
          ],
        }),
        createOrdersQuery({
          fields: [
            { type: "column", name: "TOTAL" },
            { type: "column", name: "ID" },
          ],
        }),
      );
      expect(getIsResultDirty(state)).toBe(false);
    });

    it("should not be dirty if fields with fk refs were reordered", () => {
      const fkColumn = {
        type: "column",
        name: "CATEGORY",
        sourceFieldId: ORDERS.PRODUCT_ID,
      } as const;
      const idColumn = { type: "column", name: "ID" } as const;
      const state = getState(
        createOrdersQuery({ fields: [fkColumn, idColumn] }),
        createOrdersQuery({ fields: [idColumn, fkColumn] }),
      );
      expect(getIsResultDirty(state)).toBe(false);
    });
  });

  describe("native query", () => {
    function getCard(spec: TestNativeQuerySpec) {
      return createMockCard({
        query_type: "native",
        dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, spec),
      });
    }

    function getState(
      lastRunCardQuery: TestNativeQuerySpec,
      cardQuery: TestNativeQuerySpec,
    ) {
      return getBaseState({
        card: getCard(cardQuery),
        lastRunCard: getCard(lastRunCardQuery),
      });
    }

    it("should be dirty if template-tags differ", () => {
      const state = getState(
        {
          query: "SELECT {{foo}}",
          templateTags: { foo: { type: "text", name: "foo" } },
        },
        {
          query: "SELECT {{bar}}",
          templateTags: { bar: { type: "text", name: "bar" } },
        },
      );
      expect(getIsResultDirty(state)).toBe(true);
    });

    describe("native editor selection/cursor", () => {
      function getStateWithSelectedQueryText(ranges: Range[]) {
        return getBaseState({
          card: createMockCard({
            query_type: "native",
            dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
              query: "1\n22\n333",
            }),
          }),
          uiControls: {
            nativeEditorSelectedRange: ranges,
          },
        });
      }

      [
        [{ row: 0, column: 0 }, 0] as const,
        [{ row: 1, column: 1 }, 3] as const,
        [{ row: 2, column: 3 }, 8] as const,
      ].forEach(([position, offset]) =>
        it(`should correctly determine the cursor offset for ${JSON.stringify(
          position,
        )}`, () => {
          const state = getStateWithSelectedQueryText([
            { start: position, end: position },
          ]);
          expect(getNativeEditorCursorOffset(state)).toBe(offset);
        }),
      );

      [
        [{ row: 0, column: 0 }, { row: 0, column: 0 }, ""] as const,
        [{ row: 0, column: 0 }, { row: 2, column: 3 }, "1\n22\n333"] as const,
        [{ row: 1, column: 0 }, { row: 1, column: 2 }, "22"] as const,
      ].forEach(([start, end, text]) =>
        it(`should correctly get selected text from ${JSON.stringify(
          start,
        )} to ${JSON.stringify(end)}`, () => {
          const state = getStateWithSelectedQueryText([{ start, end }]);
          expect(getNativeEditorSelectedText(state)).toBe(text);
        }),
      );

      it("should correctly get selected text when there are multiple selected ranges", () => {
        const state = getStateWithSelectedQueryText([
          { start: { row: 2, column: 0 }, end: { row: 2, column: 2 } },
          { start: { row: 0, column: 0 }, end: { row: 0, column: 2 } },
        ]);
        expect(getNativeEditorSelectedText(state)).toBe("33");
      });
    });
  });

  describe("models", () => {
    function getDataset(query: Lib.Query) {
      return createMockCard({
        id: MODEL_ID,
        type: "model",
        dataset_query: Lib.toJsQuery(query),
      });
    }

    const MODEL_ID = 1;
    const dataset = getDataset(
      Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      }),
    );
    const modelProvider = createMetadataProvider({
      metadata: createMockMetadata({
        databases: [createSampleDatabase()],
        questions: [dataset],
      }),
    });
    const adHocDatasetCard = getDataset(
      Lib.createTestQuery(modelProvider, {
        stages: [{ source: { type: "card", id: MODEL_ID } }],
      }),
    );

    it("should not be dirty if model is not changed", () => {
      const state = getBaseState({
        card: dataset,
        originalCard: dataset,
        lastRunCard: dataset,
      });
      expect(getIsResultDirty(state)).toBe(false);
    });

    it("should be dirty if model is changed", () => {
      const state = getBaseState({
        card: dataset,
        originalCard: dataset,
        lastRunCard: getDataset(
          Lib.createTestQuery(SAMPLE_PROVIDER, {
            stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
          }),
        ),
      });
      expect(getIsResultDirty(state)).toBe(true);
    });

    it("should not be dirty if model simple mode is active", () => {
      const state = getBaseState({
        card: adHocDatasetCard,
        originalCard: dataset,
        lastRunCard: adHocDatasetCard,
      });
      expect(getIsResultDirty(state)).toBe(false);
    });

    it("should be dirty when building a new question on a model", () => {
      const card = createMockCard({
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(modelProvider, {
            stages: [
              {
                source: { type: "card", id: MODEL_ID },
                aggregations: [
                  { type: "operator", operator: "count", args: [] },
                ],
              },
            ],
          }),
        ),
      });
      const state = getBaseState({
        card,
        originalCard: dataset,
        lastRunCard: dataset,
      });
      expect(getIsResultDirty(state)).toBe(true);
    });

    it("should not be dirty when the last run question is the composed model and the current question is equivalent to the original", () => {
      const state = getBaseState({
        card: dataset,
        originalCard: dataset,
        lastRunCard: adHocDatasetCard,
      });
      expect(getIsResultDirty(state)).toBe(false);
    });
  });
});

describe("getQuestionDetailsTimelineDrawerState", () => {
  it("should return a string representing the state of the question history timeline drawer", () => {
    const state = getBaseState({
      uiControls: {
        questionDetailsTimelineDrawerState: "foo",
      },
    });
    expect(getQuestionDetailsTimelineDrawerState(state)).toBe("foo");
  });
});

describe("getIsVisualized", () => {
  it("should be false when there is a `table.columns` setting only", () => {
    const state = getBaseState({
      card: createMockCard({
        display: "table",
        visualization_settings: createMockVisualizationSettings({
          "table.columns": [createMockTableColumnOrderSetting()],
        }),
      }),
    });
    expect(getIsVisualized(state)).toBe(false);
  });

  it("should be true when the table is implicitly visualized as a pivot table", () => {
    const state = getBaseState({
      card: createMockCard({
        display: "table",
      }),
      queryResults: [
        createMockDataset({
          data: createMockDatasetData({
            cols: [
              createMockColumn({
                name: "count",
                base_type: "type/Integer",
                effective_type: "type/Integer",
                source: "aggregation",
              }),
              createMockColumn({
                name: "CATEGORY",
                base_type: "type/Text",
                effective_type: "type/Text",
                source: "breakout",
              }),
              createMockColumn({
                name: "VENDOR",
                base_type: "type/Text",
                effective_type: "type/Text",
                source: "breakout",
              }),
            ],
          }),
        }),
      ],
    });
    expect(getIsVisualized(state)).toBe(true);
  });
});

describe("getShouldShowUnsavedChangesWarning", () => {
  describe("when creating or editing a model", () => {
    function getModelCard(tableId: TableId) {
      return createMockCard({
        id: 1,
        type: "model",
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(SAMPLE_PROVIDER, {
            stages: [{ source: { type: "table", id: tableId } }],
          }),
        ),
      });
    }
    const model = getModelCard(ORDERS_ID);

    it("warns when creating a new model", () => {
      const state = getBaseState({
        card: model,
        originalCard: undefined,
        uiControls: { queryBuilderMode: "dataset" },
      });
      expect(getShouldShowUnsavedChangesWarning(state)).toBe(true);
    });

    it("warns when an existing model has unsaved changes", () => {
      const state = getBaseState({
        card: getModelCard(PRODUCTS_ID),
        originalCard: model,
        uiControls: { queryBuilderMode: "dataset" },
      });
      expect(getShouldShowUnsavedChangesWarning(state)).toBe(true);
    });

    it("does not warn when the model is unchanged", () => {
      const state = getBaseState({
        card: model,
        originalCard: model,
        uiControls: { queryBuilderMode: "dataset" },
      });
      expect(getShouldShowUnsavedChangesWarning(state)).toBe(false);
    });
  });

  describe("when editing a structured question", () => {
    const card = createMockCard({
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
      ),
    });

    it("warns when modified from the notebook editor", () => {
      const state = getBaseState({
        card,
        originalCard: card,
        uiControls: {
          queryBuilderMode: "notebook",
          isModifiedFromNotebook: true,
        },
      });
      expect(getShouldShowUnsavedChangesWarning(state)).toBe(true);
    });

    it("does not warn when not modified from the notebook editor", () => {
      const state = getBaseState({
        card,
        originalCard: card,
        uiControls: {
          queryBuilderMode: "notebook",
          isModifiedFromNotebook: false,
        },
      });
      expect(getShouldShowUnsavedChangesWarning(state)).toBe(false);
    });
  });

  describe("when creating a native question", () => {
    function getNativeCard(query: string) {
      return createMockCard({
        query_type: "native",
        dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, { query }),
      });
    }

    it("warns when the new native query is non-empty", () => {
      const state = getBaseState({
        card: getNativeCard("SELECT 1"),
        uiControls: { queryBuilderMode: "view" },
      });
      expect(getShouldShowUnsavedChangesWarning(state)).toBe(true);
    });

    it("does not warn when the new native query is empty", () => {
      const state = getBaseState({
        card: getNativeCard(""),
        uiControls: { queryBuilderMode: "view" },
      });
      expect(getShouldShowUnsavedChangesWarning(state)).toBe(false);
    });

    describe("that Metabot opened", () => {
      const tagQuery = (type: "text" | "number") =>
        Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
          query: "SELECT {{x}}",
          templateTags: { x: { type, name: "x", id: "tag-x" } },
        });
      const card = createMockCard({
        query_type: "native",
        display: "table",
        dataset_query: tagQuery("text"),
        parameters: undefined,
      });
      const baselineOf = (card: Card) =>
        toMetabotCardBaseline(
          checkNotNull(getQuestion(getBaseState({ card }))),
        );

      const getState = (
        changes: Partial<Card>,
        metabotCardBaselines = [baselineOf(card)],
      ) =>
        getBaseState({
          card: { ...card, ...changes },
          metabotCardBaselines,
        });

      it("does not warn while the question is Metabot's", () => {
        expect(getShouldShowUnsavedChangesWarning(getState({}))).toBe(false);
      });

      it("does not warn on any question Metabot opened, as after Back", () => {
        const other = { ...card, display: "bar" as const };
        const state = getState({}, [baselineOf(card), baselineOf(other)]);
        expect(getShouldShowUnsavedChangesWarning(state)).toBe(false);
      });

      it("does not warn once the query builder writes the variable's parameter", () => {
        const parameters = checkNotNull(
          getQuestion(getState({}))?.applyTemplateTagParameters().card()
            .parameters,
        );
        expect(parameters).toHaveLength(1);
        expect(
          getShouldShowUnsavedChangesWarning(getState({ parameters })),
        ).toBe(false);
      });

      it.each<[string, Partial<Card>]>([
        [
          "the query",
          {
            dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
              query: "SELECT 2",
            }),
          },
        ],
        ["a variable", { dataset_query: tagQuery("number") }],
        ["the display", { display: "bar" }],
        [
          "the visualization settings",
          { visualization_settings: { "table.pivot": true } },
        ],
        [
          "where a variable's values come from",
          {
            parameters: [
              {
                id: "tag-x",
                name: "x",
                slug: "x",
                type: "category",
                values_source_type: "static-list",
                values_source_config: { values: ["a"] },
              },
            ],
          },
        ],
      ])("warns once the user changes %s", (_name, changes) => {
        expect(getShouldShowUnsavedChangesWarning(getState(changes))).toBe(
          true,
        );
      });
    });
  });
});

describe("getSubmittableQuestion", () => {
  function getTimeseriesCard(opts?: Parameters<typeof createMockCard>[0]) {
    return createMockCard({
      display: "table",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              aggregations: [{ type: "operator", operator: "count", args: [] }],
              breakouts: [
                { type: "column", name: "CREATED_AT", unit: "month" },
              ],
            },
          ],
        }),
      ),
      ...opts,
    });
  }

  it("sets the default display when the question has never been run (metabase#83091)", () => {
    const card = getTimeseriesCard();
    const state = getBaseState({ card });
    const question = checkNotNull(getQuestion(state));

    expect(getSubmittableQuestion(state, question).display()).toBe("line");
  });

  it("does not change the display after the question has been run", () => {
    const card = getTimeseriesCard();
    const state = getBaseState({
      card,
      lastRunCard: createMockCard(),
    });
    const question = checkNotNull(getQuestion(state));

    expect(getSubmittableQuestion(state, question).display()).toBe("table");
  });

  it("does not change the display for a question with a locked display", () => {
    // displayIsLocked is true for saved cards or if the user explicitly picks a display
    const card = getTimeseriesCard({ displayIsLocked: true });
    const state = getBaseState({ card });
    const question = checkNotNull(getQuestion(state));

    expect(getSubmittableQuestion(state, question).display()).toBe("table");
  });

  it("keeps chart axes of native question whose last run failed (metabase#64475)", () => {
    const card = createMockCard({
      query_type: "native",
      display: "bar",
      displayIsLocked: true,
      dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
        query:
          "SELECT CATEGORY, COUNT(*) AS C FROM PRODUCTS WHERE ID > {{id}} GROUP BY CATEGORY",
        templateTags: { id: { type: "number", name: "id" } },
      }),
      visualization_settings: {
        "graph.dimensions": ["CATEGORY"],
        "graph.metrics": ["C"],
      },
    });
    const state = getBaseState({
      card,
      lastRunCard: card,
      queryResults: [
        createMockDataset({
          status: "failed",
          error:
            "You'll need to pick a value for 'Id' before this query can run.",
          data: { rows: [], cols: [] },
        }),
      ],
    });
    const question = checkNotNull(getQuestion(state));

    expect(getSubmittableQuestion(state, question).settings()).toMatchObject({
      "graph.dimensions": ["CATEGORY"],
      "graph.metrics": ["C"],
    });
  });

  describe("column split of a pivot table", () => {
    const CATEGORY: TestBreakoutSpec = {
      type: "column",
      name: "CATEGORY",
      sourceFieldId: ORDERS.PRODUCT_ID,
    };
    const CREATED_AT: TestBreakoutSpec = {
      type: "column",
      name: "CREATED_AT",
      unit: "month",
    };

    function getPivotCard(
      breakouts: TestBreakoutSpec[],
      columnSplit: ColumnNameColumnSplitSetting,
    ) {
      return createMockCard({
        display: "pivot",
        displayIsLocked: true,
        dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              aggregations: [{ type: "operator", operator: "count", args: [] }],
              breakouts,
            },
          ],
        }),
        visualization_settings: { "pivot_table.column_split": columnSplit },
      });
    }

    function getResults(breakoutNames: string[]) {
      return [
        createMockDataset({
          data: createMockDatasetData({
            cols: [
              ...breakoutNames.map((name) =>
                createMockColumn({ name, source: "breakout" }),
              ),
              createMockColumn({ name: "count", source: "aggregation" }),
            ],
          }),
        }),
      ];
    }

    it("keeps the column split of the question when the results are of an earlier query", () => {
      const columnSplit = {
        rows: ["CATEGORY"],
        columns: ["CREATED_AT"],
        values: ["count"],
      };
      const state = getBaseState({
        card: getPivotCard([CATEGORY, CREATED_AT], columnSplit),
        lastRunCard: getPivotCard([CATEGORY], {
          rows: ["CATEGORY"],
          columns: [],
          values: ["count"],
        }),
        queryResults: getResults(["CATEGORY"]),
      });
      const question = checkNotNull(getQuestion(state));

      expect(
        getSubmittableQuestion(state, question).setting(
          "pivot_table.column_split",
        ),
      ).toEqual(columnSplit);
    });

    it("adds a column that the column split doesn't have from the results of the question's query", () => {
      const card = getPivotCard([CATEGORY, CREATED_AT], {
        rows: ["CATEGORY"],
        columns: [],
        values: ["count"],
      });
      const state = getBaseState({
        card,
        lastRunCard: card,
        queryResults: getResults(["CATEGORY", "CREATED_AT"]),
      });
      const question = checkNotNull(getQuestion(state));

      expect(
        getSubmittableQuestion(state, question).setting(
          "pivot_table.column_split",
        ),
      ).toEqual({
        rows: ["CATEGORY", "CREATED_AT"],
        columns: [],
        values: ["count"],
      });
    });
  });
});

describe("getEmbeddedParameterVisibilityGetter", () => {
  it("returns the same function for the same card", () => {
    const card = createMockCard();
    const state = getBaseState({ card });
    const nextState = getBaseState({ card });

    expect(nextState).not.toBe(state);
    expect(getEmbeddedParameterVisibilityGetter(nextState)).toBe(
      getEmbeddedParameterVisibilityGetter(state),
    );
  });

  it("returns a new function when the card changes", () => {
    const state = getBaseState({
      card: createMockCard({
        enable_embedding: true,
        embedding_params: { category: "enabled" },
      }),
    });
    const nextState = getBaseState({
      card: createMockCard({
        enable_embedding: true,
        embedding_params: { category: "locked" },
      }),
    });

    const getVisibility = getEmbeddedParameterVisibilityGetter(state);
    const getNextVisibility = getEmbeddedParameterVisibilityGetter(nextState);

    expect(getNextVisibility).not.toBe(getVisibility);
    expect(getNextVisibility("category")).toBe("locked");
  });

  it("returns null when embedding is off", () => {
    const state = getBaseState({
      card: createMockCard({
        enable_embedding: false,
        embedding_params: { category: "enabled" },
      }),
    });

    expect(getEmbeddedParameterVisibilityGetter(state)("category")).toBeNull();
  });

  it.each(["enabled", "locked"] as const)(
    "returns the stored %s value for a known slug",
    (visibility) => {
      const state = getBaseState({
        card: createMockCard({
          enable_embedding: true,
          embedding_params: { category: visibility },
        }),
      });

      expect(getEmbeddedParameterVisibilityGetter(state)("category")).toBe(
        visibility,
      );
    },
  );

  it("returns disabled for a missing slug", () => {
    const state = getBaseState({
      card: createMockCard({
        enable_embedding: true,
        embedding_params: { category: "enabled" },
      }),
    });

    expect(getEmbeddedParameterVisibilityGetter(state)("vendor")).toBe(
      "disabled",
    );
  });

  it("returns disabled when the card has no embedding params", () => {
    const state = getBaseState({
      card: createMockCard({
        enable_embedding: true,
        embedding_params: null,
      }),
    });

    expect(getEmbeddedParameterVisibilityGetter(state)("category")).toBe(
      "disabled",
    );
  });
});

describe("getCanRedoQuestionChange", () => {
  const getStateWithRedoStep = ({
    card,
    hasDataPermissions = true,
  }: {
    card: Card;
    hasDataPermissions?: boolean;
  }) => {
    const snapshot = {
      card,
      parameterValues: {},
      summaryGeneratedExpressions: [],
    };
    const entry = { snapshot, source: "query-builder", recordedAt: 0 };
    return createMockState({
      entities: createMockEntitiesState({
        databases: hasDataPermissions ? [createSampleDatabase()] : [],
      }),
      qb: createMockQueryBuilderState({
        card,
        history: { past: [], present: entry, future: [entry] },
        uiControls: createMockQueryBuilderUIControlsState({
          queryBuilderMode: "notebook",
        }),
      }),
    });
  };

  it("allows redo from a new question without a data source", () => {
    const card = Question.create({
      DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
      metadata: createMockMetadata({ databases: [createSampleDatabase()] }),
    }).card();

    expect(getCanRedoQuestionChange(getStateWithRedoStep({ card }))).toBe(true);
  });

  it("does not allow redo in a question without data permissions", () => {
    const card = createMockCard({
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: ORDERS_ID } }],
        }),
      ),
    });

    expect(
      getCanRedoQuestionChange(
        getStateWithRedoStep({ card, hasDataPermissions: false }),
      ),
    ).toBe(false);
  });
});

describe("required-filter card id selectors", () => {
  const unfilteredOrdersQuery = Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    }),
  );

  const filteredOrdersQuery = Lib.toJsQuery(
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
        },
      ],
    }),
  );

  const productsQuery = Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
    }),
  );

  type SetupOpts = {
    originalCard: Card;
    card: QueryBuilderState["card"];
    lastRunCard?: QueryBuilderState["lastRunCard"];
  };

  function getRequiredFilterQbState({
    originalCard,
    card,
    lastRunCard = card,
  }: SetupOpts) {
    const database = createRequiredFilterDatabase({
      required_filter_default: null,
    });
    return createMockState({
      entities: createMockEntitiesState({
        databases: [database],
        questions: [originalCard],
      }),
      qb: createMockQueryBuilderState({
        originalCard,
        card,
        lastRunCard,
        uiControls: createMockQueryBuilderUIControlsState({
          queryBuilderMode: "view",
        }),
      }),
    });
  }

  it("tracks storedCardId separately for draft downloads vs rendered visualizations when an edit has not run yet", () => {
    const originalCard = createMockCard({
      id: 42,
      created_at: AFTER_RULE,
      dataset_query: unfilteredOrdersQuery,
    });
    const visualEditCard = createMockCard({
      id: undefined,
      original_card_id: originalCard.id,
      display: "map",
      dataset_query: unfilteredOrdersQuery,
    });
    const unrunFilteredDraft = createMockCard({
      id: undefined,
      original_card_id: originalCard.id,
      display: "map",
      dataset_query: filteredOrdersQuery,
    });

    const beforeDraftEdit = getRequiredFilterQbState({
      originalCard,
      card: visualEditCard,
      lastRunCard: visualEditCard,
    });
    expect(getRequiredFilterStoredCardId(beforeDraftEdit)).toBe(
      originalCard.id,
    );
    expect(getRenderedRequiredFilterStoredCardId(beforeDraftEdit)).toBe(
      originalCard.id,
    );

    const withUnrunDraftEdit = getRequiredFilterQbState({
      originalCard,
      card: unrunFilteredDraft,
      lastRunCard: visualEditCard,
    });
    expect(getRequiredFilterStoredCardId(withUnrunDraftEdit)).toBeUndefined();
    expect(getRenderedRequiredFilterStoredCardId(withUnrunDraftEdit)).toBe(
      originalCard.id,
    );

    const afterFilteredRun = getRequiredFilterQbState({
      originalCard,
      card: unrunFilteredDraft,
      lastRunCard: unrunFilteredDraft,
    });
    expect(
      getRenderedRequiredFilterStoredCardId(afterFilteredRun),
    ).toBeUndefined();
  });

  it("derives getRenderedPreExistingQuestionId from lastRunCard rather than an un-run draft source change", () => {
    const originalCard = createMockCard({
      id: 77,
      created_at: BEFORE_RULE,
      dataset_query: unfilteredOrdersQuery,
    });
    const renderedEditOnOrders = createMockCard({
      id: undefined,
      original_card_id: originalCard.id,
      display: "map",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: ORDERS_ID }, limit: 2000 }],
        }),
      ),
    });
    const unrunSwitchToProducts = createMockCard({
      id: undefined,
      original_card_id: originalCard.id,
      display: "map",
      dataset_query: productsQuery,
    });

    const withUnrunSourceSwitch = getRequiredFilterQbState({
      originalCard,
      card: unrunSwitchToProducts,
      lastRunCard: renderedEditOnOrders,
    });
    expect(getRenderedPreExistingQuestionId(withUnrunSourceSwitch)).toBe(
      originalCard.id,
    );

    const afterProductsRun = getRequiredFilterQbState({
      originalCard,
      card: unrunSwitchToProducts,
      lastRunCard: unrunSwitchToProducts,
    });
    expect(getRenderedPreExistingQuestionId(afterProductsRun)).toBeUndefined();
  });
});
