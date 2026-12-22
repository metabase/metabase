import { getMainStore } from "__support__/entities-store";
import { setupFieldEndpoints } from "__support__/server-mocks";
import {
  createMockDashboardState,
  createMockState,
  createMockStoreDashboard,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { getDashboardDrillParameters } from "metabase/dashboard/click-behavior/dashboard-click-drill";
import { getParameters } from "metabase/dashboard/selectors";
import type { State } from "metabase/redux/store";
import { performUndo } from "metabase/redux/undo";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Parameter,
  ParameterId,
  ParameterValueOrArray,
} from "metabase-types/api";
import {
  createMockActionDashboardCard,
  createMockCard,
  createMockColumn,
  createMockDashboard,
  createMockDashboardCard,
  createMockField,
  createMockParameter,
  createMockQueryAction,
} from "metabase-types/api/mocks";
import { PEOPLE, createSampleDatabase } from "metabase-types/api/mocks/presets";

import {
  MATCHING_TARGET,
  PARAMETER,
  createAutoWireState,
  createOrdersDashcard,
  getAutoConnectToasts,
} from "./auto-wire-parameters/tests/setup";
import {
  REMOVE_PARAMETER,
  removeParameter,
  setActionForDashcard,
  setOrUnsetParameterValues,
  setParameterIsMultiSelect,
  setParameterMapping,
  setParameterType,
} from "./parameters";

const NATIVE_QUERY = Lib.toJsQuery(
  Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query: "SELECT 1" }),
);

const STRUCTURED_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
);

function setup(initialState: State) {
  return getMainStore(initialState);
}

describe("setParameterType", () => {
  const state = createMockState({
    dashboard: createMockDashboardState({
      dashboardId: 1,
      dashboards: {
        "1": createMockStoreDashboard({
          id: 1,
          dashcards: [1],
          parameters: [
            createMockParameter({
              id: "1",
              type: "string/=",
              sectionId: "string",
            }),
            createMockParameter({
              id: "2",
              type: "string/=",
              sectionId: "string",
              values_query_type: "list",
              values_source_type: "static-list",
              values_source_config: { values: ["Widget"] },
            }),
          ],
        }),
      },
      dashcards: {
        "1": createMockDashboardCard({
          id: 1,
          card_id: 1,
          card: createMockCard({
            id: 1,
            dataset_query: NATIVE_QUERY,
          }),
          series: [
            createMockCard({
              id: 2,
              dataset_query: NATIVE_QUERY,
            }),
            createMockCard({
              id: 3,
              dataset_query: STRUCTURED_QUERY,
            }),
            createMockCard({
              id: 4,
              dataset_query: NATIVE_QUERY,
            }),
          ],
          parameter_mappings: [
            {
              parameter_id: "1",
              card_id: 1,
              target: ["dimension", ["field", 1, null]],
            },
            {
              parameter_id: "1",
              card_id: 2,
              target: ["dimension", ["field", 1, null]],
            },
            {
              parameter_id: "1",
              card_id: 3,
              target: ["dimension", ["field", 1, null]],
            },
            {
              parameter_id: "1",
              card_id: 4,
              target: ["dimension", ["field", 1, null]],
            },
            {
              parameter_id: "2",
              card_id: 4,
              target: ["dimension", ["field", 1, null]],
            },
          ],
        }),
      },
    }),
  });

  it("should reset all parameter mappings when the section changes", async () => {
    const store = setup(state);
    await store.dispatch(setParameterType("1", "string/=", "location"));
    expect(store.getState()).toMatchObject({
      dashboard: {
        dashcards: {
          "1": {
            parameter_mappings: [{ parameter_id: "2", card_id: 4 }],
          },
        },
      },
    });
  });

  it("should reset native query parameter mappings only when the type changes but section does not", async () => {
    const store = setup(state);
    await store.dispatch(setParameterType("1", "string/!=", "string"));
    expect(store.getState()).toMatchObject({
      dashboard: {
        dashcards: {
          "1": {
            parameter_mappings: [
              { parameter_id: "1", card_id: 3 },
              { parameter_id: "2", card_id: 4 },
            ],
          },
        },
      },
    });
  });

  it("should keep values source settings when only operator changes (metabase#84852)", async () => {
    const store = setup(state);
    await store.dispatch(setParameterType("2", "string/contains", "string"));
    expect(
      getParameters(store.getState()).find(({ id }) => id === "2"),
    ).toMatchObject({
      type: "string/contains",
      values_query_type: "list",
      values_source_type: "static-list",
      values_source_config: { values: ["Widget"] },
    });
  });

  it("should keep values source settings changed while editing when only operator changes (metabase#84852)", async () => {
    const store = setup({
      ...state,
      dashboard: {
        ...state.dashboard,
        editingDashboard: createMockDashboard({
          id: 1,
          parameters: [
            createMockParameter({
              id: "2",
              type: "string/=",
              sectionId: "string",
              values_query_type: "search",
            }),
          ],
        }),
      },
    });
    await store.dispatch(setParameterType("2", "string/contains", "string"));
    expect(
      getParameters(store.getState()).find(({ id }) => id === "2"),
    ).toMatchObject({ type: "string/contains", values_query_type: "list" });
  });

  it("should reset values source settings when section changes", async () => {
    const store = setup(state);
    await store.dispatch(setParameterType("2", "number/=", "number"));
    const parameter = getParameters(store.getState()).find(
      ({ id }) => id === "2",
    );
    expect(parameter).toMatchObject({ type: "number/=" });
    expect(parameter).not.toHaveProperty("values_query_type");
    expect(parameter).not.toHaveProperty("values_source_type");
    expect(parameter).not.toHaveProperty("values_source_config");
  });
});

describe("setParameterType with native template tags", () => {
  const nativeQuery = Lib.toJsQuery(
    Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
      query: "SELECT * FROM PEOPLE WHERE {{source}} AND NAME = {{name}}",
      templateTags: {
        source: {
          "display-name": "Source",
          type: "dimension",
          "field-id": PEOPLE.SOURCE,
          "widget-type": "string/=",
        },
        name: { "display-name": "Name", type: "text" },
      },
    }),
  );

  const state = createMockState({
    entities: createMockEntitiesState({
      databases: [createSampleDatabase()],
    }),
    dashboard: createMockDashboardState({
      dashboardId: 1,
      dashboards: {
        "1": createMockStoreDashboard({
          id: 1,
          dashcards: [1],
          parameters: [
            createMockParameter({
              id: "1",
              type: "string/=",
              sectionId: "string",
            }),
          ],
        }),
      },
      dashcards: {
        "1": createMockDashboardCard({
          id: 1,
          card_id: 1,
          card: createMockCard({ id: 1, dataset_query: nativeQuery }),
          parameter_mappings: [
            {
              parameter_id: "1",
              card_id: 1,
              target: [
                "dimension",
                ["template-tag", "source"],
                { "stage-number": 0 },
              ],
            },
            {
              parameter_id: "1",
              card_id: 1,
              target: ["variable", ["template-tag", "name"]],
            },
          ],
        }),
      },
    }),
  });

  it("should keep native mappings that new operator can still target (metabase#86918)", async () => {
    const store = setup(state);
    await store.dispatch(setParameterType("1", "string/contains", "string"));
    expect(store.getState().dashboard.dashcards[1].parameter_mappings).toEqual([
      {
        parameter_id: "1",
        card_id: 1,
        target: [
          "dimension",
          ["template-tag", "source"],
          { "stage-number": 0 },
        ],
      },
    ]);
  });
});

describe("setParameterIsMultiSelect", () => {
  it.each([
    {
      isMultiSelect: false,
      currentDefault: ["A", "B"],
      expectedDefault: ["A"],
    },
    {
      isMultiSelect: false,
      currentDefault: [1, 2],
      expectedDefault: [1],
    },
    {
      isMultiSelect: true,
      currentDefault: ["A", "B"],
      expectedDefault: ["A", "B"],
    },
    {
      isMultiSelect: false,
      currentDefault: null,
      expectedDefault: null,
    },
    {
      isMultiSelect: false,
      currentDefault: "ABC",
      expectedDefault: "ABC",
    },
  ])(
    "should coerce the default parameter value when no longer multi-select",
    async ({ isMultiSelect, currentDefault, expectedDefault }) => {
      const store = setup(
        createMockState({
          dashboard: createMockDashboardState({
            dashboardId: 1,
            dashboards: {
              "1": createMockStoreDashboard({
                id: 1,
                parameters: [
                  createMockParameter({ id: "123", default: currentDefault }),
                ],
              }),
            },
          }),
        }),
      );
      await store.dispatch(setParameterIsMultiSelect("123", isMultiSelect));
      const [parameter] = getParameters(store.getState());
      expect(parameter.default).toEqual(expectedDefault);
    },
  );
});

describe("removeParameter", () => {
  it("should return the `parameterId` as `payload.id` (metabase#33826)", async () => {
    const store = setup(
      createMockState({
        dashboard: createMockDashboardState({
          dashboardId: 1,
          dashboards: {
            "1": createMockStoreDashboard({
              id: 1,
              parameters: [
                createMockParameter({ id: "123" }),
                createMockParameter({ id: "456" }),
              ],
            }),
          },
        }),
      }),
    );

    const result = await store.dispatch(removeParameter("123"));

    expect(result).toEqual({
      type: REMOVE_PARAMETER,
      payload: { id: "123" },
    });
  });

  it("should unlink the removed parameter from the parameters it filtered (metabase#49556)", async () => {
    const store = setup(
      createMockState({
        dashboard: createMockDashboardState({
          dashboardId: 1,
          dashboards: {
            "1": createMockStoreDashboard({
              id: 1,
              parameters: [
                createMockParameter({
                  id: "target",
                  filteringParameters: ["source", "other"],
                }),
                createMockParameter({ id: "source" }),
                createMockParameter({ id: "other" }),
              ],
            }),
          },
        }),
      }),
    );

    await store.dispatch(removeParameter("source"));

    const parameters = getParameters(store.getState());
    expect(parameters.map(({ id }) => id)).toEqual(["target", "other"]);
    expect(parameters[0].filteringParameters).toEqual(["other"]);
  });
});

describe("setParameterMapping", () => {
  it("snapshots the mapping just set so auto-wire undo does not clear it", async () => {
    const dashcard = createOrdersDashcard({ seriesCardIds: [2] });
    const store = setup(createAutoWireState([dashcard]));
    const userMapping = {
      parameter_id: PARAMETER.id,
      card_id: dashcard.card.id,
      target: MATCHING_TARGET,
    };

    await store.dispatch(
      setParameterMapping(
        PARAMETER.id,
        dashcard.id,
        dashcard.card.id,
        MATCHING_TARGET,
      ),
    );

    expect(
      store.getState().dashboard.dashcards[dashcard.id].parameter_mappings,
    ).toEqual([userMapping]);

    const autoWireToast = getAutoConnectToasts(store.getState())[0];
    await store.dispatch(performUndo(autoWireToast.id));

    expect(
      store.getState().dashboard.dashcards[dashcard.id].parameter_mappings,
    ).toEqual([
      userMapping,
      {
        parameter_id: PARAMETER.id,
        card_id: 2,
        target: MATCHING_TARGET,
      },
    ]);

    const undoToast = store
      .getState()
      .undo.find(({ type }) => type === "filterAutoConnectDone");
    await store.dispatch(performUndo(undoToast!.id));

    expect(
      store.getState().dashboard.dashcards[dashcard.id].parameter_mappings,
    ).toEqual([userMapping]);
  });

  describe("QUE2-326: updates ID parameter type when mapped to a field", () => {
    function setupIdMapping({
      fieldId,
      fieldBaseType,
    }: {
      fieldId: number | undefined;
      fieldBaseType: string;
    }) {
      const state = createMockState({
        dashboard: createMockDashboardState({
          dashboardId: 1,
          dashboards: {
            "1": createMockStoreDashboard({
              id: 1,
              dashcards: [1],
              parameters: [
                createMockParameter({
                  id: "id-param",
                  type: "id",
                  sectionId: "id",
                }),
              ],
            }),
          },
          dashcards: {
            "1": createMockDashboardCard({
              id: 1,
              card_id: 1,
              card: createMockCard({
                id: 1,
                dataset_query: STRUCTURED_QUERY,
              }),
            }),
          },
        }),
      });

      if (fieldId != null) {
        setupFieldEndpoints(
          createMockField({ id: fieldId, base_type: fieldBaseType }),
        );
      }

      const store = setup(state);
      return { store };
    }

    it("should update type to number/= when mapped to a numeric field by ID", async () => {
      const { store } = setupIdMapping({
        fieldId: 42,
        fieldBaseType: "type/Integer",
      });
      await store.dispatch(
        setParameterMapping("id-param", 1, 1, [
          "dimension",
          ["field", 42, null],
        ]),
      );
      const [param] = getParameters(store.getState());
      expect(param.type).toBe("number/=");
      expect(param.sectionId).toBe("id");
    });

    it("should update type to string/= when mapped to a text field by ID", async () => {
      const { store } = setupIdMapping({
        fieldId: 43,
        fieldBaseType: "type/Text",
      });
      await store.dispatch(
        setParameterMapping("id-param", 1, 1, [
          "dimension",
          ["field", 43, null],
        ]),
      );
      const [param] = getParameters(store.getState());
      expect(param.type).toBe("string/=");
    });

    it("should update type to number/= when mapped to a numeric field by name", async () => {
      const { store } = setupIdMapping({
        fieldId: undefined,
        fieldBaseType: "type/Integer",
      });
      await store.dispatch(
        setParameterMapping("id-param", 1, 1, [
          "dimension",
          ["field", "USER_ID", { "base-type": "type/Integer" }],
        ]),
      );
      const [param] = getParameters(store.getState());
      expect(param.type).toBe("number/=");
    });

    it("should update type to string/= when mapped to a text field by name", async () => {
      const { store } = setupIdMapping({
        fieldId: undefined,
        fieldBaseType: "type/Text",
      });
      await store.dispatch(
        setParameterMapping("id-param", 1, 1, [
          "dimension",
          ["field", "EMAIL", { "base-type": "type/Text" }],
        ]),
      );
      const [param] = getParameters(store.getState());
      expect(param.type).toBe("string/=");
    });

    it("should not change type for non-id parameters", async () => {
      const state = createMockState({
        dashboard: createMockDashboardState({
          dashboardId: 1,
          dashboards: {
            "1": createMockStoreDashboard({
              id: 1,
              dashcards: [1],
              parameters: [
                createMockParameter({
                  id: "str-param",
                  type: "string/=",
                  sectionId: "string",
                }),
              ],
            }),
          },
          dashcards: {
            "1": createMockDashboardCard({
              id: 1,
              card_id: 1,
              card: createMockCard({
                id: 1,
                dataset_query: STRUCTURED_QUERY,
              }),
            }),
          },
        }),
      });
      const store = setup(state);
      await store.dispatch(
        setParameterMapping("str-param", 1, 1, [
          "dimension",
          ["field", 42, null],
        ]),
      );
      const [param] = getParameters(store.getState());
      expect(param.type).toBe("string/=");
    });
  });
});

describe("setOrUnsetParameterValues", () => {
  it("should set parameter value to default when parameter is required and has a default value", async () => {
    const store = setup(
      createMockState({
        dashboard: createMockDashboardState({
          dashboardId: 1,
          dashboards: {
            "1": createMockStoreDashboard({
              id: 1,
              parameters: [
                createMockParameter({
                  id: "123",
                  default: "default-value",
                  required: true,
                }),
              ],
            }),
          },
          parameterValues: {
            "123": "current-value",
          },
        }),
      }),
    );

    await store.dispatch(setOrUnsetParameterValues([["123", "current-value"]]));

    const state = store.getState();
    expect(state.dashboard.parameterValues["123"]).toBe("default-value");
  });

  it("should set parameter to provided value when parameter does not have a default value", async () => {
    const store = setup(
      createMockState({
        dashboard: createMockDashboardState({
          dashboardId: 1,
          dashboards: {
            "1": createMockStoreDashboard({
              id: 1,
              parameters: [
                createMockParameter({
                  id: "123",
                }),
              ],
            }),
          },
          parameterValues: {
            "123": "current-value",
          },
        }),
      }),
    );

    await store.dispatch(setOrUnsetParameterValues([["123", "current-value"]]));

    const state = store.getState();
    expect(state.dashboard.parameterValues["123"]).toBe(null);
  });

  it("should not reset any value when only some mapped values match the current values (metabase#59049)", async () => {
    const store = setupWithParameterValues({
      parameters: [
        createMockParameter({ id: "category" }),
        createMockParameter({ id: "vendor" }),
      ],
      parameterValues: { category: ["Gadget"], vendor: null },
    });

    await store.dispatch(
      setOrUnsetParameterValues([
        ["category", ["Gadget"]],
        ["vendor", ["Price, Schultz and Daniel"]],
      ]),
    );

    expect(store.getState().dashboard.parameterValues).toMatchObject({
      category: ["Gadget"],
      vendor: ["Price, Schultz and Daniel"],
    });

    await store.dispatch(
      setOrUnsetParameterValues([
        ["category", ["Gadget"]],
        ["vendor", ["Price, Schultz and Daniel"]],
      ]),
    );

    expect(store.getState().dashboard.parameterValues).toMatchObject({
      category: null,
      vendor: null,
    });
  });

  it("should set and then reset a number filter when the same column value is clicked twice (metabase#56716)", async () => {
    const parameter = createMockParameter({
      id: "number-param",
      slug: "number",
      type: "number/=",
    });
    const store = setupWithParameterValues({
      parameters: [parameter],
      parameterValues: {},
    });
    const getClickedPairs = () =>
      getDashboardDrillParameters({
        column: createMockColumn({ name: "RATING" }),
        value: 4.6,
        data: [
          {
            col: createMockColumn({
              name: "RATING",
              base_type: "type/Float",
              effective_type: "type/Float",
            }),
            value: 4.6,
          },
        ],
        settings: {
          click_behavior: {
            type: "crossfilter",
            parameterMapping: {
              [parameter.id]: {
                id: parameter.id,
                source: { type: "column", id: "RATING", name: "Rating" },
                target: { type: "parameter", id: parameter.id },
              },
            },
          },
        },
        extraData: {
          dashboard: createMockDashboard({ id: 1, parameters: [parameter] }),
          parameters: [parameter],
        },
      });

    await store.dispatch(setOrUnsetParameterValues(getClickedPairs()));
    expect(store.getState().dashboard.parameterValues[parameter.id]).toEqual([
      4.6,
    ]);

    await store.dispatch(setOrUnsetParameterValues(getClickedPairs()));
    expect(store.getState().dashboard.parameterValues[parameter.id]).toBe(null);
  });
});

interface SetupWithParameterValuesOpts {
  parameters: Parameter[];
  parameterValues: Record<ParameterId, ParameterValueOrArray | null>;
}

function setupWithParameterValues({
  parameters,
  parameterValues,
}: SetupWithParameterValuesOpts) {
  return setup(
    createMockState({
      dashboard: createMockDashboardState({
        dashboardId: 1,
        dashboards: {
          "1": createMockStoreDashboard({ id: 1, parameters }),
        },
        parameterValues,
      }),
    }),
  );
}

describe("setActionForDashcard", () => {
  const MODEL_ID = 10;
  const dashcard = createMockActionDashboardCard({
    id: 1,
    card_id: MODEL_ID,
    action_id: 1,
  });

  const setupActionDashcard = () =>
    setup(
      createMockState({
        dashboard: createMockDashboardState({
          dashboardId: 1,
          dashboards: {
            "1": createMockStoreDashboard({ id: 1, dashcards: [1] }),
          },
          dashcards: { "1": dashcard },
        }),
      }),
    );

  it("drops the old model when a data action is chosen", async () => {
    const store = setupActionDashcard();
    await store.dispatch(
      setActionForDashcard(
        dashcard,
        createMockQueryAction({ id: 2, model_id: null }),
      ),
    );
    expect(store.getState().dashboard.dashcards[1]).toMatchObject({
      action_id: 2,
      card_id: null,
    });
  });

  it("uses the model of a chosen model action", async () => {
    const store = setupActionDashcard();
    await store.dispatch(
      setActionForDashcard(
        dashcard,
        createMockQueryAction({ id: 3, model_id: 20 }),
      ),
    );
    expect(store.getState().dashboard.dashcards[1]).toMatchObject({
      action_id: 3,
      card_id: 20,
    });
  });
});
