import { createMockMetadata } from "__support__/metadata";
import { deserializeCardFromUrl } from "metabase/common/utils/card";
import { getTargetsForQuestion } from "metabase/dashboard/utils/click-behavior";
import { isAlwaysDefaultClickAction } from "metabase/visualizations/types";
import type { ComputedVisualizationSettings } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { ClickBehavior } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardTab,
  createMockParameter,
  createMockVisualizerDashboardCard,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  PRODUCTS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { DashboardClickAction } from "./DashboardClickAction";
import {
  getClickBehavior,
  getDashboardDrillLinkUrl,
  getDashboardDrillParameters,
  getDashboardDrillTab,
  getDashboardDrillType,
  getDashboardDrillUrl,
} from "./dashboard-click-drill";

const rootClickBehavior: ClickBehavior = {
  type: "link",
  linkType: "url",
  linkTemplate: "",
};
const metricClickBehavior: ClickBehavior = { type: "actionMenu" };
const dimensionClickBehavior: ClickBehavior = { type: "crossfilter" };

const metricColumn = createMockColumn({ name: "count" });
const dimensionColumn = createMockColumn({ name: "CATEGORY" });

function buildSettings({
  columns = {},
  root,
}: {
  columns?: Record<string, ClickBehavior>;
  root?: ClickBehavior;
} = {}): ComputedVisualizationSettings {
  const column_settings = Object.fromEntries(
    Object.entries(columns).map(([name, click_behavior]) => [
      JSON.stringify(["name", name]),
      { click_behavior },
    ]),
  );
  const settings: ComputedVisualizationSettings = {
    column_settings,
    column: ({ name }) => ({ click_behavior: columns[name] }),
  };
  if (root) {
    settings.click_behavior = root;
  }
  return settings;
}

describe("getClickBehavior", () => {
  it("does not inherit another table column's click behavior through row dimensions (#82956)", () => {
    const clickBehavior = getClickBehavior({
      column: metricColumn,
      dimensions: [{ column: dimensionColumn, value: "Gadget" }],
      settings: buildSettings({
        columns: { CATEGORY: dimensionClickBehavior },
      }),
      extraData: { dashcard: createMockDashboardCard() },
    });

    expect(clickBehavior).toBeUndefined();
  });

  it.each([
    { description: "explicit", behavior: rootClickBehavior },
    { description: "default", behavior: undefined },
  ])(
    "uses the chart's $description behavior instead of retained table column actions (#73448)",
    ({ behavior }) => {
      const clickBehavior = getClickBehavior({
        column: metricColumn,
        dimensions: [{ column: dimensionColumn, value: "Gadget" }],
        extraData: {
          dashcard: createMockVisualizerDashboardCard({
            card: createMockCard({ display: "table" }),
            visualization_settings: {
              visualization: {
                display: "bar",
                settings: {},
                columnValuesMapping: {},
              },
            },
          }),
        },
        settings: {
          ...buildSettings({
            root: behavior,
            columns: {
              count: metricClickBehavior,
              CATEGORY: dimensionClickBehavior,
            },
          }),
          // Charts' computed column settings do not expose retained table click actions.
          column: () => ({}),
        },
      });

      expect(clickBehavior).toBe(behavior);
    },
  );

  it.each([
    { description: "configured", behavior: metricClickBehavior },
    { description: "default", behavior: undefined },
  ])(
    "uses only the table column's $description behavior when a card action remains",
    ({ behavior }) => {
      const clickBehavior = getClickBehavior({
        column: metricColumn,
        dimensions: [{ column: dimensionColumn, value: "Gadget" }],
        extraData: { dashcard: createMockDashboardCard() },
        settings: {
          ...buildSettings({ root: rootClickBehavior }),
          column: () => ({ click_behavior: behavior }),
        },
      });

      expect(clickBehavior).toBe(behavior);
    },
  );

  describe("on Detail dashcards (#84760)", () => {
    const urlClickBehavior: ClickBehavior = {
      type: "link",
      linkType: "url",
      linkTemplate: "https://example.com/?q={{name}}",
    };
    const cardDashboardLink: ClickBehavior = {
      type: "link",
      linkType: "dashboard",
      targetId: 2,
    };
    const nameColumn = createMockColumn({ name: "name" });
    const objectCard = createMockCard({ display: "object" });

    it("uses clicked column's behavior without card behavior", () => {
      const clickBehavior = getClickBehavior({
        column: nameColumn,
        extraData: { dashcard: createMockDashboardCard({ card: objectCard }) },
        settings: buildSettings({ columns: { name: urlClickBehavior } }),
      });

      expect(clickBehavior).toBe(urlClickBehavior);
    });

    it("uses card behavior over clicked column's behavior", () => {
      const clickBehavior = getClickBehavior({
        column: nameColumn,
        extraData: {
          dashcard: createMockDashboardCard({
            card: objectCard,
            visualization_settings: { click_behavior: rootClickBehavior },
          }),
        },
        settings: buildSettings({
          root: rootClickBehavior,
          columns: { name: urlClickBehavior },
        }),
      });

      expect(clickBehavior).toBe(rootClickBehavior);
    });

    it("uses question's card behavior over clicked column's behavior", () => {
      const clickBehavior = getClickBehavior({
        column: nameColumn,
        extraData: {
          dashcard: createMockDashboardCard({
            card: createMockCard({
              display: "object",
              visualization_settings: { click_behavior: rootClickBehavior },
            }),
          }),
        },
        settings: buildSettings({
          root: rootClickBehavior,
          columns: { name: urlClickBehavior },
        }),
      });

      expect(clickBehavior).toBe(rootClickBehavior);
    });

    it("uses no behavior when settings drop stored card behavior", () => {
      const clickBehavior = getClickBehavior({
        column: nameColumn,
        extraData: {
          dashcard: createMockDashboardCard({
            card: objectCard,
            visualization_settings: { click_behavior: cardDashboardLink },
          }),
        },
        settings: buildSettings({ columns: { name: urlClickBehavior } }),
      });

      expect(clickBehavior).toBeUndefined();
    });

    it("uses card behavior when clicked column has none", () => {
      const clickBehavior = getClickBehavior({
        column: nameColumn,
        extraData: {
          dashcard: createMockDashboardCard({
            card: objectCard,
            visualization_settings: { click_behavior: rootClickBehavior },
          }),
        },
        settings: buildSettings({
          root: rootClickBehavior,
          columns: { id: urlClickBehavior },
        }),
      });

      expect(clickBehavior).toBe(rootClickBehavior);
    });

    it("keeps table rule when visualizer shows Detail question as table", () => {
      const clickBehavior = getClickBehavior({
        column: nameColumn,
        extraData: {
          dashcard: createMockVisualizerDashboardCard({
            card: objectCard,
            visualization_settings: {
              visualization: {
                display: "table",
                settings: {},
                columnValuesMapping: {},
              },
            },
          }),
        },
        settings: buildSettings({
          root: rootClickBehavior,
          columns: { id: urlClickBehavior },
        }),
      });

      expect(clickBehavior).toBeUndefined();
    });
  });
});

const stateColumn = createMockColumn({ name: "STATE" });

const createdAtMonthColumn = createMockColumn({
  name: "CREATED_AT",
  base_type: "type/DateTime",
  effective_type: "type/DateTime",
  unit: "month",
});

const targetDashboard = createMockDashboard({
  id: 2,
  parameters: [
    createMockParameter({
      id: "target-param",
      name: "State",
      slug: "state",
      type: "category",
    }),
    createMockParameter({
      id: "size-param",
      name: "Size",
      slug: "size",
      type: "category",
      default: "L",
    }),
  ],
});

const dashboardLink: ClickBehavior = {
  type: "link",
  linkType: "dashboard",
  targetId: 2,
  tabId: 7,
  parameterMapping: {
    "target-param": {
      id: "target-param",
      source: { type: "column", id: "STATE", name: "State" },
      target: { type: "parameter", id: "target-param" },
    },
  },
};

const drillExtraData = {
  dashboard: createMockDashboard({ id: 1 }),
  dashboards: { 2: targetDashboard },
  questions: { 5: createMockCard({ id: 5 }) },
  parameters: [],
};

describe("getDashboardDrillType", () => {
  it("resolves a URL link", () => {
    const type = getDashboardDrillType({
      settings: buildSettings({
        root: { type: "link", linkType: "url", linkTemplate: "https://x" },
      }),
    });

    expect(type).toBe("link-url");
  });

  it("resolves a link to another dashboard", () => {
    const type = getDashboardDrillType({
      settings: buildSettings({ root: dashboardLink }),
      extraData: drillExtraData,
    });

    expect(type).toBe("dashboard-url");
  });

  it("resolves a link to the current dashboard as a reset", () => {
    const type = getDashboardDrillType({
      settings: buildSettings({
        root: {
          type: "link",
          linkType: "dashboard",
          targetId: 1,
          parameterMapping: {},
        },
      }),
      extraData: {
        dashboard: createMockDashboard({ id: 1 }),
        dashboards: { 1: createMockDashboard({ id: 1 }) },
      },
    });

    expect(type).toBe("dashboard-reset");
  });

  it("resolves a question link", () => {
    const type = getDashboardDrillType({
      settings: buildSettings({
        root: {
          type: "link",
          linkType: "question",
          targetId: 5,
          parameterMapping: {},
        },
      }),
      extraData: drillExtraData,
    });

    expect(type).toBe("question-url");
  });

  it("resolves a link to the current dashboard without separately loaded target metadata", () => {
    const type = getDashboardDrillType({
      settings: buildSettings({ root: dashboardLink }),
      extraData: { dashboard: targetDashboard },
    });

    expect(type).toBe("dashboard-reset");
  });

  it("resolves a link to an accessible tab of the current public dashboard (#84384)", () => {
    const type = getDashboardDrillType({
      settings: buildSettings({ root: dashboardLink }),
      extraData: {
        dashboard: createMockDashboard({
          id: "299ff06a-c478-40a9-aaa7-24f85207d4f2",
          tabs: [createMockDashboardTab({ id: 7, dashboard_id: 2 })],
        }),
      },
    });

    expect(type).toBe("dashboard-reset");
  });

  it.each([
    { description: "another dashboard", dashboardId: 3, tabId: 7 },
    { description: "an unavailable tab", dashboardId: 2, tabId: 8 },
  ])(
    "does not resolve a public link targeting $description without target metadata",
    ({ dashboardId, tabId }) => {
      const type = getDashboardDrillType({
        settings: buildSettings({ root: dashboardLink }),
        extraData: {
          dashboard: createMockDashboard({
            id: "299ff06a-c478-40a9-aaa7-24f85207d4f2",
            tabs: [
              createMockDashboardTab({ id: tabId, dashboard_id: dashboardId }),
            ],
          }),
        },
      });

      expect(type).toBeNull();
    },
  );

  it("resolves no drill when the link target is not loaded in extraData", () => {
    const type = getDashboardDrillType({
      settings: buildSettings({ root: dashboardLink }),
      extraData: { dashboard: createMockDashboard({ id: 1 }) },
    });

    expect(type).toBeNull();
  });

  it("resolves no drill when the question link target is not loaded in extraData", () => {
    // Static embedding loads no link targets, so these links must not open
    const type = getDashboardDrillType({
      settings: buildSettings({
        root: {
          type: "link",
          linkType: "question",
          targetId: 5,
          parameterMapping: {},
        },
      }),
      extraData: { dashboard: createMockDashboard({ id: 1 }), questions: {} },
    });

    expect(type).toBeNull();
  });
});

describe("getDashboardDrillTab", () => {
  it("returns the tab targeted by a dashboard link", () => {
    const tabId = getDashboardDrillTab({
      settings: buildSettings({ root: dashboardLink }),
      extraData: drillExtraData,
    });

    expect(tabId).toBe(7);
  });
});

describe("getDashboardDrillParameters", () => {
  it("pairs mapped parameter ids with clicked values", () => {
    const pairs = getDashboardDrillParameters({
      settings: buildSettings({
        root: {
          type: "crossfilter",
          parameterMapping: {
            "current-param": {
              id: "current-param",
              source: { type: "column", id: "STATE", name: "State" },
              target: { type: "parameter", id: "current-param" },
            },
          },
        },
      }),
      data: [{ col: stateColumn, value: "CA" }],
      extraData: {
        dashboard: createMockDashboard({ id: 1 }),
        parameters: [
          createMockParameter({
            id: "current-param",
            name: "State",
            slug: "state",
            type: "category",
          }),
        ],
      },
    });

    expect(pairs).toEqual([["current-param", "CA"]]);
  });

  it("updates every mapped filter at once, formatting each value for its parameter", () => {
    const pairs = getDashboardDrillParameters({
      settings: buildSettings({
        root: {
          type: "crossfilter",
          parameterMapping: {
            "text-param": {
              id: "text-param",
              source: { type: "column", id: "count", name: "Count" },
              target: { type: "parameter", id: "text-param" },
            },
            "date-param": {
              id: "date-param",
              source: {
                type: "column",
                id: "CREATED_AT",
                name: "Created At: Month",
              },
              target: { type: "parameter", id: "date-param" },
            },
          },
        },
      }),
      data: [
        { col: createMockColumn({ name: "count" }), value: 64 },
        {
          col: createdAtMonthColumn,
          value: "2025-07-01T00:00:00Z",
        },
      ],
      extraData: {
        dashboard: createMockDashboard({ id: 1 }),
        parameters: [
          createMockParameter({
            id: "text-param",
            slug: "filter-text",
            type: "string/=",
          }),
          createMockParameter({
            id: "date-param",
            slug: "filter-time",
            type: "date/month-year",
          }),
        ],
      },
    });

    expect(pairs).toEqual([
      ["text-param", 64],
      ["date-param", "2025-07"],
    ]);
  });
});

describe("getDashboardDrillUrl", () => {
  it("builds the target dashboard URL with defaults, mapped values, and tab", () => {
    const url = getDashboardDrillUrl({
      settings: buildSettings({ root: dashboardLink }),
      data: [{ col: stateColumn, value: "CA" }],
      extraData: drillExtraData,
    });

    expect(url).toBe("/dashboard/2?state=CA&size=L&tab=7");
  });

  it("uses the tab of the clicked table dashcard's column click behavior (metabase#34447)", () => {
    const tableDashcard = createMockDashboardCard({
      card: createMockCard({ display: "table" }),
    });
    const productIdColumn = createMockColumn({ name: "PRODUCT_ID" });
    const getUrlForTab = (tabId: number) =>
      getDashboardDrillUrl({
        column: productIdColumn,
        settings: buildSettings({
          columns: {
            PRODUCT_ID: {
              type: "link",
              linkType: "dashboard",
              targetId: 3,
              tabId,
              parameterMapping: {},
            },
          },
        }),
        data: [{ col: productIdColumn, value: 14 }],
        extraData: {
          dashboard: createMockDashboard({ id: 1 }),
          dashcard: tableDashcard,
          dashboards: { 3: createMockDashboard({ id: 3, parameters: [] }) },
        },
      });

    expect(getUrlForTab(11)).toBe("/dashboard/3?tab=11");
    expect(getUrlForTab(12)).toBe("/dashboard/3?tab=12");
  });

  it("omits the tab and filter params when the link has no tab and the target has no filters", () => {
    const url = getDashboardDrillUrl({
      settings: buildSettings({
        root: {
          type: "link",
          linkType: "dashboard",
          targetId: 3,
          tabId: undefined,
          parameterMapping: {},
        },
      }),
      data: [{ col: stateColumn, value: "CA" }],
      extraData: {
        ...drillExtraData,
        dashboards: { 3: createMockDashboard({ id: 3, parameters: [] }) },
      },
    });

    expect(url).toBe("/dashboard/3?");
  });
});

describe("DashboardClickAction with a question link", () => {
  it("opens the target question filtered by a clicked boolean custom column value", () => {
    const metadata = createMockMetadata({
      databases: [createSampleDatabase()],
    });
    const query = Lib.createTestQuery(createMetadataProvider({ metadata }), {
      stages: [
        {
          source: { type: "table", id: PRODUCTS_ID },
          expressions: [
            {
              name: "Boolean column",
              value: {
                type: "operator",
                operator: "starts-with",
                args: [
                  { type: "column", name: "CATEGORY" },
                  { type: "literal", value: "Gi" },
                ],
              },
            },
          ],
        },
      ],
    });
    const targetCard = createMockCard({
      id: 5,
      dataset_query: Lib.toJsQuery(query),
    });
    const target = getTargetsForQuestion(
      new Question(targetCard, metadata),
    ).find(({ name }) => name === "Boolean column");
    if (target == null) {
      throw new Error("Boolean column target not found");
    }
    const booleanColumn = createMockColumn({
      name: "Boolean column",
      base_type: "type/Boolean",
      effective_type: "type/Boolean",
    });

    const sourceCard = createMockCard({ id: 1, display: "table" });

    const actions = DashboardClickAction({
      question: new Question(sourceCard, metadata),
      clicked: {
        column: booleanColumn,
        value: false,
        data: [{ col: booleanColumn, value: false }],
        settings: buildSettings({
          columns: {
            "Boolean column": {
              type: "link",
              linkType: "question",
              targetId: 5,
              parameterMapping: {
                [target.id]: {
                  id: target.id,
                  source: {
                    type: "column",
                    id: "Boolean column",
                    name: "Boolean column",
                  },
                  target: target.target,
                },
              },
            },
          },
        }),
        extraData: {
          dashboard: createMockDashboard({ id: 1 }),
          dashcard: createMockDashboardCard({
            card_id: sourceCard.id,
            card: sourceCard,
          }),
          questions: { 5: targetCard },
        },
      },
    });

    expect(actions).toHaveLength(1);
    const [action] = actions;
    const url =
      isAlwaysDefaultClickAction(action) && "url" in action
        ? action.url?.()
        : undefined;
    expect(url).toMatch(/^\/question#/);
    const drilledQuery = new Question(
      deserializeCardFromUrl(url?.split("#")[1] ?? ""),
      metadata,
    ).query();
    expect(
      Lib.filters(drilledQuery, 0).map(
        (filter) => Lib.displayInfo(drilledQuery, 0, filter).displayName,
      ),
    ).toEqual(["Boolean column is false"]);
  });
});

describe("DashboardClickAction with a question link from a metric", () => {
  it("opens the target question filtered by the clicked metric value of a chart point", () => {
    const metadata = createMockMetadata({
      databases: [createSampleDatabase()],
    });
    const provider = createMetadataProvider({ metadata });
    const targetCard = createMockCard({
      id: 5,
      name: "Orders",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(provider, {
          stages: [{ source: { type: "table", id: ORDERS_ID } }],
        }),
      ),
    });
    const target = getTargetsForQuestion(
      new Question(targetCard, metadata),
    ).find(({ name }) => name === "User ID");
    if (target == null) {
      throw new Error("User ID target not found");
    }
    const metricCard = createMockCard({
      id: 1,
      type: "metric",
      display: "line",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(provider, {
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
    });
    const createdAtColumn = createMockColumn({
      id: ORDERS.CREATED_AT,
      name: "CREATED_AT",
      display_name: "Created At: Month",
      base_type: "type/DateTime",
      effective_type: "type/DateTime",
      source: "breakout",
    });
    const countColumn = createMockColumn({
      name: "count",
      display_name: "Count",
      base_type: "type/Integer",
      effective_type: "type/Integer",
      source: "aggregation",
    });

    const actions = DashboardClickAction({
      question: new Question(metricCard, metadata),
      clicked: {
        column: countColumn,
        value: 92,
        dimensions: [
          { column: createdAtColumn, value: "2025-02-01T00:00:00Z" },
        ],
        data: [
          { col: createdAtColumn, value: "2025-02-01T00:00:00Z" },
          { col: countColumn, value: 92 },
        ],
        settings: buildSettings({
          root: {
            type: "link",
            linkType: "question",
            targetId: targetCard.id,
            parameterMapping: {
              [target.id]: {
                id: target.id,
                source: { type: "column", id: "count", name: "Count" },
                target: target.target,
              },
            },
          },
        }),
        extraData: {
          dashboard: createMockDashboard({ id: 1 }),
          dashcard: createMockDashboardCard({
            card_id: metricCard.id,
            card: metricCard,
          }),
          questions: { [targetCard.id]: targetCard },
        },
      },
    });

    expect(actions).toHaveLength(1);
    const [action] = actions;
    const url =
      isAlwaysDefaultClickAction(action) && "url" in action
        ? action.url?.()
        : undefined;
    expect(url).toMatch(/^\/question#/);
    const drilledQuestion = new Question(
      deserializeCardFromUrl(url?.split("#")[1] ?? ""),
      metadata,
    );
    const drilledQuery = drilledQuestion.query();
    expect(drilledQuestion.card().original_card_id).toBe(targetCard.id);
    expect(
      Lib.filters(drilledQuery, 0).map(
        (filter) => Lib.displayInfo(drilledQuery, 0, filter).displayName,
      ),
    ).toEqual(["User ID is 92"]);
  });
});

describe("DashboardClickAction with a question link from a table column", () => {
  it("opens the saved question filtered by the clicked text value (metabase#48829)", () => {
    const metadata = createMockMetadata({
      databases: [createSampleDatabase()],
    });
    const questionCard = createMockCard({
      id: 48829,
      name: "Issue 48829",
      display: "table",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(createMetadataProvider({ metadata }), {
          stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
        }),
      ),
    });
    const target = getTargetsForQuestion(
      new Question(questionCard, metadata),
    ).find(({ name }) => name === "Title");
    if (target == null) {
      throw new Error("Title target not found");
    }
    const idColumn = createMockColumn({
      id: PRODUCTS.ID,
      name: "ID",
      display_name: "ID",
      base_type: "type/BigInteger",
      effective_type: "type/BigInteger",
      semantic_type: "type/PK",
    });
    const titleColumn = createMockColumn({
      id: PRODUCTS.TITLE,
      name: "TITLE",
      display_name: "Title",
      base_type: "type/Text",
      effective_type: "type/Text",
      semantic_type: "type/Title",
    });
    const categoryColumn = createMockColumn({
      id: PRODUCTS.CATEGORY,
      name: "CATEGORY",
      display_name: "Category",
      base_type: "type/Text",
      effective_type: "type/Text",
      semantic_type: "type/Category",
    });

    const actions = DashboardClickAction({
      question: new Question(questionCard, metadata),
      clicked: {
        column: titleColumn,
        value: "Rustic Paper Wallet",
        data: [
          { col: idColumn, value: 1 },
          { col: titleColumn, value: "Rustic Paper Wallet" },
          { col: categoryColumn, value: "Gizmo" },
        ],
        settings: buildSettings({
          columns: {
            TITLE: {
              type: "link",
              linkType: "question",
              targetId: questionCard.id,
              parameterMapping: {
                [target.id]: {
                  id: target.id,
                  source: { type: "column", id: "TITLE", name: "Title" },
                  target: target.target,
                },
              },
            },
          },
        }),
        extraData: {
          dashboard: createMockDashboard({ id: 1 }),
          dashcard: createMockDashboardCard({
            card_id: questionCard.id,
            card: questionCard,
          }),
          questions: { [questionCard.id]: questionCard },
        },
      },
    });

    expect(actions).toHaveLength(1);
    const [action] = actions;
    const url =
      isAlwaysDefaultClickAction(action) && "url" in action
        ? action.url?.()
        : undefined;
    expect(url).toMatch(/^\/question#/);
    const drilledQuestion = new Question(
      deserializeCardFromUrl(url?.split("#")[1] ?? ""),
      metadata,
    );
    const drilledQuery = drilledQuestion.query();
    expect(drilledQuestion.card().original_card_id).toBe(questionCard.id);
    expect(
      Lib.filters(drilledQuery, -1).map(
        (filter) => Lib.displayInfo(drilledQuery, -1, filter).displayName,
      ),
    ).toEqual(["Title is Rustic Paper Wallet"]);
  });
});

describe("getDashboardDrillLinkUrl", () => {
  it("renders the link template with clicked values", () => {
    const url = getDashboardDrillLinkUrl({
      settings: buildSettings({
        root: {
          type: "link",
          linkType: "url",
          linkTemplate: "https://metabase.test/{{count}}",
        },
      }),
      data: [{ col: createMockColumn({ name: "count" }), value: 42 }],
    });

    expect(url).toBe("https://metabase.test/42");
  });

  it("fills dashboard filter values and clicked column values into the link template", () => {
    const url = getDashboardDrillLinkUrl({
      settings: buildSettings({
        root: {
          type: "link",
          linkType: "url",
          linkTemplate:
            "https://metabase.com/{{filter-text}}/{{count}}/{{CREATED_AT}}",
        },
      }),
      data: [
        { col: createdAtMonthColumn, value: "2026-10-01T00:00:00Z" },
        { col: createMockColumn({ name: "count" }), value: 1 },
      ],
      extraData: {
        dashboard: createMockDashboard({
          parameters: [
            createMockParameter({
              id: "text-param",
              name: "Text filter",
              slug: "filter-text",
            }),
          ],
        }),
        parameterValuesBySlug: { "filter-text": "Dell Adams" },
      },
    });

    expect(url).toBe("https://metabase.com/Dell%20Adams/1/2026-10");
  });
});

describe("DashboardClickAction", () => {
  it("creates a click-behavior action for the configured chart behavior", () => {
    const actions = DashboardClickAction({
      question: new Question(createMockCard(), createMockMetadata()),
      clicked: {
        column: metricColumn,
        dimensions: [{ column: dimensionColumn, value: "Gadget" }],
        extraData: { dashboard: {}, parameters: [] },
        settings: buildSettings({
          root: { type: "crossfilter", parameterMapping: {} },
        }),
      },
    });

    expect(actions).toHaveLength(1);
    expect(actions[0]).toMatchObject({
      name: "click_behavior",
      defaultAlways: true,
    });
  });

  it("returns no action when no click behavior is configured for the clicked target", () => {
    const actions = DashboardClickAction({
      question: new Question(createMockCard(), createMockMetadata()),
      clicked: {
        column: metricColumn,
        dimensions: [{ column: dimensionColumn, value: "Gadget" }],
        extraData: { dashboard: {}, parameters: [] },
      },
      settings: buildSettings(),
    });

    expect(actions).toHaveLength(0);
  });
});
