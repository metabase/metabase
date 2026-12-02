import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Series, TestBreakoutSpec } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
  createMockTableColumnOrderSetting,
  createMockVisualizationSettings,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  SAMPLE_DB_ID,
} from "metabase-types/api/mocks/presets";

import {
  type ColumnInfo,
  syncVizSettings,
  syncVizSettingsWithQuery,
  syncVizSettingsWithSeries,
} from "./sync-viz-settings";

describe("syncVizSettings", () => {
  describe("table.columns", () => {
    it("should not update the setting if the order of columns has changed", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PEOPLE__ID" },
      ];
      const newColumns: ColumnInfo[] = [oldColumns[1], oldColumns[0]];
      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({
            name: "ID",
            enabled: true,
          }),
          createMockTableColumnOrderSetting({
            name: "ID_2",
            enabled: false,
          }),
        ],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual(oldSettings);
    });

    it("should handle adding new columns with column.name changes", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PEOPLE__ID" },
      ];
      const newColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PRODUCTS__ID" },
        { name: "ID_3", key: "PEOPLE__ID" },
      ];

      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({
            name: "ID",
            enabled: true,
          }),
          createMockTableColumnOrderSetting({
            name: "ID_2",
            enabled: false,
          }),
        ],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "ID", enabled: true },
          { name: "ID_3", enabled: false },
          { name: "ID_2", enabled: true },
        ],
      });
    });

    it("should place a new column after its preceding column instead of appending it (metabase#82476)", () => {
      const oldColumns: ColumnInfo[] = ["a", "b", "c", "d", "e"].map(
        (name) => ({ name, key: name }),
      );
      const newColumns: ColumnInfo[] = ["a", "b", "z", "c", "d", "e"].map(
        (name) => ({ name, key: name }),
      );
      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({ name: "a", enabled: true }),
          createMockTableColumnOrderSetting({ name: "b", enabled: true }),
          createMockTableColumnOrderSetting({ name: "c", enabled: false }),
          createMockTableColumnOrderSetting({ name: "d", enabled: true }),
          createMockTableColumnOrderSetting({ name: "e", enabled: true }),
        ],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns, {
        placeNewColumnsInQueryOrder: true,
      });
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "a", enabled: true },
          { name: "b", enabled: true },
          { name: "z", enabled: true },
          { name: "c", enabled: false },
          { name: "d", enabled: true },
          { name: "e", enabled: true },
        ],
      });
    });

    it("should keep the user's column order when placing a new column", () => {
      const oldColumns: ColumnInfo[] = ["a", "b", "c", "d"].map((name) => ({
        name,
        key: name,
      }));
      const newColumns: ColumnInfo[] = ["a", "b", "z", "c", "d"].map(
        (name) => ({ name, key: name }),
      );
      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({ name: "d", enabled: true }),
          createMockTableColumnOrderSetting({ name: "a", enabled: true }),
          createMockTableColumnOrderSetting({ name: "b", enabled: true }),
          createMockTableColumnOrderSetting({ name: "c", enabled: true }),
        ],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns, {
        placeNewColumnsInQueryOrder: true,
      });
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "d", enabled: true },
          { name: "a", enabled: true },
          { name: "b", enabled: true },
          { name: "z", enabled: true },
          { name: "c", enabled: true },
        ],
      });
    });

    it("should place a new column first when no column precedes it", () => {
      const oldColumns: ColumnInfo[] = ["a", "b"].map((name) => ({
        name,
        key: name,
      }));
      const newColumns: ColumnInfo[] = ["z", "a", "b"].map((name) => ({
        name,
        key: name,
      }));
      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({ name: "b", enabled: true }),
          createMockTableColumnOrderSetting({ name: "a", enabled: true }),
        ],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns, {
        placeNewColumnsInQueryOrder: true,
      });
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "z", enabled: true },
          { name: "b", enabled: true },
          { name: "a", enabled: true },
        ],
      });
    });

    it("should keep the query order of adjacent new columns", () => {
      const oldColumns: ColumnInfo[] = ["a", "b"].map((name) => ({
        name,
        key: name,
      }));
      const newColumns: ColumnInfo[] = ["a", "y", "z", "b"].map((name) => ({
        name,
        key: name,
      }));
      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({ name: "a", enabled: true }),
          createMockTableColumnOrderSetting({ name: "b", enabled: false }),
        ],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns, {
        placeNewColumnsInQueryOrder: true,
      });
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "a", enabled: true },
          { name: "y", enabled: true },
          { name: "z", enabled: true },
          { name: "b", enabled: false },
        ],
      });
    });

    it("should handle removing columns with column.name changes", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "TOTAL", key: "TOTAL" },
        { name: "ID_2", key: "PRODUCTS__ID" },
        { name: "ID_3", key: "PEOPLE__ID" },
      ];
      const newColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "TOTAL", key: "TOTAL" },
        { name: "ID_2", key: "PEOPLE__ID" },
      ];
      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({
            name: "ID",
            enabled: true,
          }),
          createMockTableColumnOrderSetting({
            name: "TOTAL",
            enabled: false,
          }),
          createMockTableColumnOrderSetting({
            name: "ID_2",
            enabled: false,
          }),
          createMockTableColumnOrderSetting({
            name: "ID_3",
            enabled: true,
          }),
        ],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "ID", enabled: true },
          { name: "TOTAL", enabled: false },
          { name: "ID_2", enabled: true },
        ],
      });
    });

    it("should preserve settings for columns that are not present both in old and new columns", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "TOTAL", key: "TOTAL" },
      ];
      const newColumns: ColumnInfo[] = [{ name: "ID", key: "ID" }];
      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({
            name: "ID",
            enabled: true,
          }),
          createMockTableColumnOrderSetting({
            name: "TOTAL",
            enabled: true,
          }),
          createMockTableColumnOrderSetting({
            name: "TAX",
            enabled: false,
          }),
        ],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "ID", enabled: true },
          { name: "TAX", enabled: false },
        ],
      });
    });

    it("should not create duplicate entries when there is a mismatch between old columns and current settings (metabase#54547)", () => {
      const oldColumns: ColumnInfo[] = [{ name: "A", key: "__A" }];
      const newColumns: ColumnInfo[] = [
        { name: "A", key: "__A" },
        { name: "B", key: "__B" },
        { name: "C", key: "__C" },
      ];
      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({
            name: "A",
            enabled: true,
          }),
          createMockTableColumnOrderSetting({
            name: "B",
            enabled: true,
          }),
        ],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "table.columns": [
          createMockTableColumnOrderSetting({
            name: "A",
            enabled: true,
          }),
          createMockTableColumnOrderSetting({
            name: "B",
            enabled: true,
          }),
          createMockTableColumnOrderSetting({
            name: "C",
            enabled: true,
          }),
        ],
      });
    });

    it("should not create duplicate entries when there is a mismatch between old columns and current settings and column names have changed (metabase#54547)", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PEOPLE__ID" },
      ];
      const newColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PRODUCTS__ID" },
        { name: "ID_3", key: "PEOPLE__ID" },
      ];

      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({
            name: "ID",
            enabled: true,
          }),
          createMockTableColumnOrderSetting({
            name: "ID_3",
            enabled: false,
          }),
        ],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "ID", enabled: true },
          { name: "ID_3", enabled: false },
          { name: "ID_2", enabled: true },
        ],
      });
    });
  });

  describe("column_settings", () => {
    it("should handle adding new columns with column.name changes", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PEOPLE__ID" },
      ];
      const newColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PRODUCTS__ID" },
        { name: "ID_3", key: "PEOPLE__ID" },
      ];
      const oldSettings = createMockVisualizationSettings({
        column_settings: {
          '["name","ID"]': { column_title: "@ID" },
          '["name","ID_2"]': { column_title: "ID@" },
        },
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        column_settings: {
          '["name","ID"]': { column_title: "@ID" },
          '["name","ID_3"]': { column_title: "ID@" },
        },
      });
    });
  });

  describe("graph.metrics", () => {
    it("should not update the setting if the order of columns has changed", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PEOPLE__ID" },
      ];
      const newColumns: ColumnInfo[] = [oldColumns[1], oldColumns[0]];
      const oldSettings = createMockVisualizationSettings({
        "graph.metrics": ["ID", "ID_2"],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual(oldSettings);
    });

    it("should handle adding new columns with column.name changes", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PEOPLE__ID" },
      ];
      const newColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PRODUCTS__ID", isAggregation: true },
        { name: "ID_3", key: "PEOPLE__ID" },
      ];
      const oldSettings = createMockVisualizationSettings({
        "graph.metrics": ["ID", "ID_2"],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "graph.metrics": ["ID", "ID_3", "ID_2"],
      });
    });

    it("should not add new columns if they are not coming from aggregation", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PEOPLE__ID" },
      ];
      const newColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PRODUCTS__ID" },
        { name: "ID_3", key: "PEOPLE__ID" },
      ];
      const oldSettings = createMockVisualizationSettings({
        "graph.metrics": ["ID", "ID_2"],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "graph.metrics": ["ID", "ID_3"],
      });
    });

    it("should handle removing columns with column.name changes", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "TOTAL", key: "TOTAL" },
        { name: "ID_2", key: "PRODUCTS__ID" },
        { name: "ID_3", key: "PEOPLE__ID" },
      ];
      const newColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "TOTAL", key: "TOTAL" },
        { name: "ID_2", key: "PEOPLE__ID" },
      ];
      const oldSettings = createMockVisualizationSettings({
        "graph.metrics": ["ID", "TOTAL", "ID_2", "ID_3"],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "graph.metrics": ["ID", "TOTAL", "ID_2"],
      });
    });

    it("should preserve settings for columns that are not present both in old and new columns", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "TOTAL", key: "TOTAL" },
      ];
      const newColumns: ColumnInfo[] = [{ name: "ID", key: "ID" }];
      const oldSettings = createMockVisualizationSettings({
        "graph.metrics": ["ID", "TOTAL", "TAX"],
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "graph.metrics": ["ID", "TAX"],
      });
    });
  });

  describe("pivot_table", () => {
    it("should handle adding new columns with column.name changes", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PEOPLE__ID" },
        { name: "count", key: "count" },
      ];
      const newColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PRODUCTS__ID" },
        { name: "ID_3", key: "PEOPLE__ID" },
        { name: "count", key: "count" },
      ];
      const oldSettings = createMockVisualizationSettings({
        "pivot_table.column_split": {
          rows: ["ID_2"],
          columns: ["ID"],
          values: ["count"],
        },
        "pivot_table.collapsed_rows": {
          rows: ["ID_2"],
          value: ["1"],
        },
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "pivot_table.column_split": {
          rows: ["ID_3"],
          columns: ["ID"],
          values: ["count"],
        },
        "pivot_table.collapsed_rows": {
          rows: ["ID_3"],
          value: ["1"],
        },
      });
    });

    it("should handle removing columns with column.name changes", () => {
      const oldColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PRODUCTS__ID" },
        { name: "ID_3", key: "PEOPLE__ID" },
        { name: "count", key: "count" },
      ];
      const newColumns: ColumnInfo[] = [
        { name: "ID", key: "ID" },
        { name: "ID_2", key: "PEOPLE__ID" },
        { name: "count", key: "count" },
      ];
      const oldSettings = createMockVisualizationSettings({
        "pivot_table.column_split": {
          rows: ["ID_3"],
          columns: ["ID_2", "ID"],
          values: ["count"],
        },
        "pivot_table.collapsed_rows": {
          rows: ["ID_3"],
          value: ["1"],
        },
      });

      const newSettings = syncVizSettings(oldSettings, newColumns, oldColumns);
      expect(newSettings).toEqual({
        "pivot_table.column_split": {
          rows: ["ID_2"],
          columns: ["ID"],
          values: ["count"],
        },
        "pivot_table.collapsed_rows": {
          rows: ["ID_2"],
          value: ["1"],
        },
      });
    });
  });
});

describe("syncVizSettingsWithQuery", () => {
  describe("table.columns", () => {
    it("should not duplicate a hidden breakout column when it is removed and added again (metabase#22382)", () => {
      const createQuery = (breakouts: TestBreakoutSpec[]) =>
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              aggregations: [{ type: "operator", operator: "count", args: [] }],
              breakouts,
            },
          ],
        });
      const queryWithBreakout = createQuery([
        { type: "column", name: "CREATED_AT", unit: "month" },
      ]);
      const queryWithoutBreakout = createQuery([]);
      const settingsWithHiddenBreakout = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({
            name: "CREATED_AT",
            enabled: false,
          }),
          createMockTableColumnOrderSetting({ name: "count", enabled: true }),
        ],
      });

      const settingsWithoutBreakout = syncVizSettingsWithQuery(
        settingsWithHiddenBreakout,
        queryWithoutBreakout,
        queryWithBreakout,
      );
      expect(settingsWithoutBreakout["table.columns"]).toEqual([
        { name: "count", enabled: true },
      ]);

      const settingsWithBreakout = syncVizSettingsWithQuery(
        settingsWithoutBreakout,
        queryWithBreakout,
        queryWithoutBreakout,
      );
      expect(settingsWithBreakout["table.columns"]).toEqual([
        { name: "count", enabled: true },
        { name: "CREATED_AT", enabled: true },
      ]);
    });

    it("should handle adding new columns with column.name changes", () => {
      const oldQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            fields: [
              { type: "column", name: "ID" },
              { type: "column", name: "ID", sourceFieldId: ORDERS.USER_ID },
            ],
          },
        ],
      });

      const newQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            fields: [
              { type: "column", name: "ID" },
              { type: "column", name: "ID", sourceFieldId: ORDERS.PRODUCT_ID },
              { type: "column", name: "ID", sourceFieldId: ORDERS.USER_ID },
            ],
          },
        ],
      });

      const oldSettings = createMockVisualizationSettings({
        "table.columns": [
          createMockTableColumnOrderSetting({
            name: "ID",
            enabled: true,
          }),
          createMockTableColumnOrderSetting({
            name: "ID_2",
            enabled: false,
          }),
        ],
      });

      const newSettings = syncVizSettingsWithQuery(
        oldSettings,
        newQuery,
        oldQuery,
      );
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "ID", enabled: true },
          { name: "ID_3", enabled: false },
          { name: "ID_2", enabled: true },
        ],
      });
    });
  });

  describe("graph.metrics", () => {
    it("should handle adding new columns", () => {
      const oldQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [
              {
                type: "operator",
                operator: "sum",
                args: [{ type: "column", name: "TOTAL" }],
              },
            ],
            breakouts: [{ type: "column", name: "CREATED_AT" }],
          },
        ],
      });
      const newQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [
              {
                type: "operator",
                operator: "sum",
                args: [{ type: "column", name: "TOTAL" }],
              },
              {
                type: "operator",
                operator: "sum",
                args: [{ type: "column", name: "SUBTOTAL" }],
              },
            ],
            breakouts: [{ type: "column", name: "CREATED_AT" }],
          },
        ],
      });
      const oldSettings = createMockVisualizationSettings({
        "graph.metrics": ["sum"],
      });

      const newSettings = syncVizSettingsWithQuery(
        oldSettings,
        newQuery,
        oldQuery,
      );
      expect(newSettings).toEqual({
        "graph.metrics": ["sum", "sum_2"],
      });
    });
  });

  describe("graph.dimensions", () => {
    it("should drop removed breakout and keep selected metrics when breakout changes (metabase#42540)", () => {
      const createQuery = (breakoutName: string) =>
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              aggregations: [
                { type: "operator", operator: "count", args: [] },
                {
                  type: "operator",
                  operator: "sum",
                  args: [{ type: "column", name: "TOTAL" }],
                },
              ],
              breakouts: [{ type: "column", name: breakoutName }],
            },
          ],
        });
      const oldSettings = createMockVisualizationSettings({
        "graph.dimensions": ["CREATED_AT"],
        "graph.metrics": ["count"],
      });

      const newSettings = syncVizSettingsWithQuery(
        oldSettings,
        createQuery("TAX"),
        createQuery("CREATED_AT"),
      );
      expect(newSettings).toEqual({
        "graph.dimensions": ["TAX"],
        "graph.metrics": ["count"],
      });
    });

    it("should replace removed breakout in dimensions when one of two breakouts is replaced", () => {
      const createQuery = (breakoutName: string) =>
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              aggregations: [{ type: "operator", operator: "count", args: [] }],
              breakouts: [
                { type: "column", name: "CREATED_AT" },
                { type: "column", name: breakoutName },
              ],
            },
          ],
        });
      const oldSettings = createMockVisualizationSettings({
        "graph.dimensions": ["CREATED_AT", "TAX"],
        "graph.metrics": ["count"],
      });

      const newSettings = syncVizSettingsWithQuery(
        oldSettings,
        createQuery("TOTAL"),
        createQuery("TAX"),
      );
      expect(newSettings).toEqual({
        "graph.dimensions": ["CREATED_AT", "TOTAL"],
        "graph.metrics": ["count"],
      });
    });

    it("should keep swapped dimension order when series breakout is replaced", () => {
      const createQuery = (breakoutName: string) =>
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              aggregations: [{ type: "operator", operator: "count", args: [] }],
              breakouts: [
                { type: "column", name: breakoutName },
                { type: "column", name: "QUANTITY" },
              ],
            },
          ],
        });
      const oldSettings = createMockVisualizationSettings({
        "graph.dimensions": ["QUANTITY", "CREATED_AT"],
        "graph.metrics": ["count"],
      });

      const newSettings = syncVizSettingsWithQuery(
        oldSettings,
        createQuery("TAX"),
        createQuery("CREATED_AT"),
      );
      expect(newSettings).toEqual({
        "graph.dimensions": ["QUANTITY", "TAX"],
        "graph.metrics": ["count"],
      });
    });
  });
});

describe("syncVizSettingsWithSeries", () => {
  const query = Lib.nativeQuery(
    SAMPLE_DB_ID,
    Lib.metadataProvider(SAMPLE_DB_ID, SAMPLE_METADATA),
    "SELECT * FROM ORDERS",
  );

  describe("table.columns", () => {
    const newSeries: Series = [
      {
        card: createMockCard(),
        data: createMockDatasetData({
          cols: [
            createMockColumn({ name: "ID", source: "native" }),
            createMockColumn({ name: "ID_2", source: "native" }),
            createMockColumn({ name: "ID_3", source: "native" }),
          ],
        }),
      },
    ];
    const oldSeries: Series = [
      {
        card: createMockCard(),
        data: createMockDatasetData({
          cols: [
            createMockColumn({ name: "ID", source: "native" }),
            createMockColumn({ name: "ID_2", source: "native" }),
          ],
        }),
      },
    ];
    const oldSettings = createMockVisualizationSettings({
      "table.columns": [
        createMockTableColumnOrderSetting({
          name: "ID",
          enabled: true,
        }),
        createMockTableColumnOrderSetting({
          name: "ID_2",
          enabled: false,
        }),
      ],
    });

    it("should handle adding new columns without column.name changes", () => {
      const newSettings = syncVizSettingsWithSeries(
        oldSettings,
        query,
        newSeries,
        oldSeries,
      );
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "ID", enabled: true },
          { name: "ID_2", enabled: false },
          { name: "ID_3", enabled: true },
        ],
      });
    });

    it("should place a new column at its query position (metabase#82476)", () => {
      const seriesWithNewMiddleColumn: Series = [
        {
          card: createMockCard(),
          data: createMockDatasetData({
            cols: [
              createMockColumn({ name: "ID", source: "native" }),
              createMockColumn({ name: "NEW", source: "native" }),
              createMockColumn({ name: "ID_2", source: "native" }),
            ],
          }),
        },
      ];

      const newSettings = syncVizSettingsWithSeries(
        oldSettings,
        query,
        seriesWithNewMiddleColumn,
        oldSeries,
      );
      expect(newSettings).toEqual({
        "table.columns": [
          { name: "ID", enabled: true },
          { name: "NEW", enabled: true },
          { name: "ID_2", enabled: false },
        ],
      });
    });

    it("should ignore updates if there are errors in new query results", () => {
      const newSettings = syncVizSettingsWithSeries(
        oldSettings,
        query,
        newSeries.map((singleSeries) => ({
          ...singleSeries,
          error: { status: 500 },
        })),
        oldSeries,
      );
      expect(newSettings).toEqual(oldSettings);
    });

    it("should ignore updates if there are errors in old query results", () => {
      const newSettings = syncVizSettingsWithSeries(
        oldSettings,
        query,
        newSeries,
        oldSeries.map((singleSeries) => ({
          ...singleSeries,
          error: { status: 500 },
        })),
      );
      expect(newSettings).toEqual(oldSettings);
    });
  });

  describe("graph.metrics", () => {
    const newSeries: Series = [
      {
        card: createMockCard(),
        data: createMockDatasetData({
          cols: [
            createMockColumn({ name: "COUNT", source: "native" }),
            createMockColumn({ name: "AVG", source: "native" }),
            createMockColumn({ name: "CREATED_AT", source: "native" }),
          ],
        }),
      },
    ];
    const oldSeries: Series = [
      {
        card: createMockCard(),
        data: createMockDatasetData({
          cols: [
            createMockColumn({ name: "COUNT", source: "native" }),
            createMockColumn({ name: "CREATED_AT", source: "native" }),
          ],
        }),
      },
    ];
    const oldSettings = createMockVisualizationSettings({
      "graph.metrics": ["COUNT"],
    });

    it("should ignore metric column updates for native queries", () => {
      const newSettings = syncVizSettingsWithSeries(
        oldSettings,
        query,
        newSeries,
        oldSeries,
      );
      expect(newSettings).toEqual(oldSettings);
    });
  });
});
