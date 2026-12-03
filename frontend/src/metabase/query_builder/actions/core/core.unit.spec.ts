import { getMainStore } from "__support__/entities-store";
import { createMockMetadataFromState } from "__support__/metadata";
import {
  setupCardCreateEndpoint,
  setupCardDataset,
  setupCardQueryMetadataEndpoint,
} from "__support__/server-mocks";
import {
  createMockQueryBuilderState,
  createMockQueryBuilderUIControlsState,
  createMockState,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { waitFor } from "__support__/ui";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  CardDisplayType,
  TestTemplateTag,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockColumn,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  createOrdersTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { setParameterValue } from "../../store/actions";

import { apiCreateQuestion, setParameterValueToDefault } from "./core";

registerVisualizations();

const TAG_ID = "category-tag";

interface SetupOpts {
  tag: Partial<TestTemplateTag>;
}

async function setup({ tag }: SetupOpts) {
  const card = createMockCard({
    query_type: "native",
    dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "select * from products where category = {{category}}",
      templateTags: {
        category: {
          id: TAG_ID,
          name: "category",
          "display-name": "Category",
          type: "text",
          ...tag,
        },
      },
    }),
  });
  const state = createMockState({
    entities: createMockEntitiesState({ databases: [createSampleDatabase()] }),
    qb: createMockQueryBuilderState({ card }),
  });
  const dispatch = jest.fn();

  await setParameterValueToDefault(TAG_ID)(dispatch, () => state);

  return { dispatch };
}

describe("setParameterValueToDefault", () => {
  it("should set the parameter value to the default value of its template tag", async () => {
    const { dispatch } = await setup({ tag: { default: "Gizmo" } });

    expect(dispatch).toHaveBeenCalledWith(setParameterValue(TAG_ID, "Gizmo"));
  });

  it("should not set a value when the template tag has no default value", async () => {
    const { dispatch } = await setup({ tag: { default: undefined } });

    expect(dispatch).not.toHaveBeenCalledWith(
      expect.objectContaining({ type: setParameterValue.toString() }),
    );
  });
});

const CREATED_MODEL_ID = 1;

const ORDERS_COLUMNS = (createOrdersTable().fields ?? []).map((field) =>
  createMockColumn({
    ...field,
    id: Number(field.id),
    source: "fields",
    field_ref: ["field", Number(field.id), null],
  }),
);

interface CreateModelSetupOpts {
  display: CardDisplayType;
  visualizationSettings: VisualizationSettings;
}

async function setupCreateModel({
  display,
  visualizationSettings,
}: CreateModelSetupOpts) {
  const database = createSampleDatabase();
  const state = createMockState({
    entities: createMockEntitiesState({ databases: [database] }),
  });
  const model = new Question(
    createMockUnsavedCard({
      display,
      visualization_settings: visualizationSettings,
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    }),
    createMockMetadataFromState(state),
  )
    .setType("model")
    .setDisplayName("Orders model");
  const store = getMainStore({
    ...state,
    qb: createMockQueryBuilderState({
      card: model.card(),
      uiControls: createMockQueryBuilderUIControlsState({
        queryBuilderMode: "dataset",
      }),
    }),
  });
  setupCardCreateEndpoint();
  setupCardQueryMetadataEndpoint(
    createMockCard({ id: CREATED_MODEL_ID }),
    createMockCardQueryMetadata({ databases: [database] }),
  );
  setupCardDataset({ dataset: { data: { cols: ORDERS_COLUMNS } } });

  await apiCreateQuestion(model)(store.dispatch, store.getState);
  await waitFor(() => expect(store.getState().qb.queryStatus).toBe("complete"));

  return { store };
}

describe("apiCreateQuestion", () => {
  it.each<CreateModelSetupOpts>([
    {
      display: "list",
      visualizationSettings: {
        "list.columns": { left: ["ID"], right: ["QUANTITY"] },
      },
    },
    {
      display: "table",
      visualizationSettings: {
        column_settings: { '["name","QUANTITY"]': { column_title: "Qty" } },
      },
    },
  ])(
    "should keep display and visualization settings of new $display model once its query completes",
    async ({ display, visualizationSettings }) => {
      const { store } = await setupCreateModel({
        display,
        visualizationSettings,
      });
      const { card } = store.getState().qb;

      expect(card?.id).toBe(CREATED_MODEL_ID);
      expect(card?.display).toBe(display);
      expect(card?.visualization_settings).toEqual(
        expect.objectContaining(visualizationSettings),
      );
    },
  );
});
