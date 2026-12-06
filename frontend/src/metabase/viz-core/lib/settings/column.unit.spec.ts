import { mockSettings } from "__support__/settings";
import { formatNumber } from "metabase/utils/formatting";
import { checkNotNull } from "metabase/utils/types";
import type {
  DatasetColumn,
  Series,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockColumn,
  createMockSingleSeries,
} from "metabase-types/api/mocks";

import { registerSettingWidgets } from "../registry";
import { getComputedSettings } from "../settings";
import { getSettingsWidgets } from "../widgets";

import {
  NUMBER_COLUMN_SETTINGS,
  columnSettings,
  tableColumnSettings,
} from "./column";

function seriesWithColumn(column?: Partial<DatasetColumn>): Series {
  return [
    createMockSingleSeries(
      {},
      {
        data: {
          cols: [
            createMockColumn({
              name: "foo",
              base_type: "type/Float",
              semantic_type: "type/Currency",
              ...column,
            }),
          ],
        },
      },
    ),
  ];
}

describe("column settings", () => {
  describe("number format inheritance", () => {
    afterEach(() => {
      mockSettings();
    });

    it("uses thousands by default", () => {
      mockSettings();
      const series = seriesWithColumn({ semantic_type: null });
      const column = series[0].data.cols[0];
      const computed = getComputedSettings(columnSettings(), series, {});

      expect(formatNumber(125000, computed.column?.(column))).toBe("125,000");
    });

    it("inherits the instance preset and supports field and question overrides", () => {
      mockSettings({
        "custom-formatting": {
          "type/Number": { number_format: "lakh-crore" },
        },
      });
      const series = seriesWithColumn({ semantic_type: null });
      const column = series[0].data.cols[0];
      const inherited = getComputedSettings(columnSettings(), series, {});
      expect(formatNumber(125000, inherited.column?.(column))).toBe("1,25,000");

      const fieldSeries = seriesWithColumn({
        semantic_type: null,
        settings: { number_format: "thousands" },
      });
      const fieldColumn = fieldSeries[0].data.cols[0];
      const fieldComputed = getComputedSettings(
        columnSettings(),
        fieldSeries,
        {},
      );
      expect(formatNumber(125000, fieldComputed.column?.(fieldColumn))).toBe(
        "125,000",
      );

      const questionComputed = getComputedSettings(
        columnSettings(),
        fieldSeries,
        {
          column_settings: {
            '["name","foo"]': { number_format: "lakh-crore" },
          },
        },
      );
      expect(formatNumber(125000, questionComputed.column?.(fieldColumn))).toBe(
        "1,25,000",
      );
    });
  });

  describe("currency position inheritance", () => {
    afterEach(() => {
      mockSettings();
    });

    it("should inherit currency position and override one column without affecting another", () => {
      mockSettings({
        "custom-formatting": {
          "type/Currency": { currency_position: "after" },
        },
      });
      const cols = ["Euros", "Dollars"].map((name) =>
        createMockColumn({
          name,
          base_type: "type/Float",
          semantic_type: "type/Currency",
        }),
      );
      const series = [createMockSingleSeries({}, { data: { cols } })];
      const stored: VisualizationSettings = {
        column_settings: {
          '["name","Euros"]': {
            currency: "EUR",
            currency_in_header: false,
            decimals: 0,
          },
          '["name","Dollars"]': {
            currency: "USD",
            currency_in_header: false,
            decimals: 0,
          },
        },
      };
      const formatColumns = (settings: VisualizationSettings) => {
        const computed = getComputedSettings(
          columnSettings(),
          series,
          settings,
        );
        return cols.map((column) => formatNumber(2, computed.column?.(column)));
      };

      expect(formatColumns(stored)).toEqual(["2\u00a0€", "2\u00a0$"]);
      expect(
        formatColumns({
          ...stored,
          column_settings: {
            ...stored.column_settings,
            '["name","Dollars"]': {
              ...stored.column_settings?.['["name","Dollars"]'],
              currency_position: "before",
            },
          },
        }),
      ).toEqual(["2\u00a0€", "$2"]);
    });

    it("should default to before the amount", () => {
      mockSettings();
      const series = seriesWithColumn();
      const computed = getComputedSettings(columnSettings(), series, {});

      expect(computed.column?.(series[0].data.cols[0]).currency_position).toBe(
        "before",
      );
    });

    it("should use the instance default unless the field or question overrides it", () => {
      mockSettings({
        "custom-formatting": {
          "type/Currency": { currency_position: "after" },
        },
      });
      const series = seriesWithColumn();
      const computed = getComputedSettings(columnSettings(), series, {});
      expect(computed.column?.(series[0].data.cols[0]).currency_position).toBe(
        "after",
      );

      const fieldSeries = seriesWithColumn({
        settings: { currency_position: "before" },
      });
      const fieldComputed = getComputedSettings(
        columnSettings(),
        fieldSeries,
        {},
      );
      expect(
        fieldComputed.column?.(fieldSeries[0].data.cols[0]).currency_position,
      ).toBe("before");

      const questionComputed = getComputedSettings(
        columnSettings(),
        fieldSeries,
        {
          column_settings: {
            '["name","foo"]': { currency_position: "after" },
          },
        },
      );
      expect(
        questionComputed.column?.(fieldSeries[0].data.cols[0])
          .currency_position,
      ).toBe("after");
    });
  });

  it("should find by column name", () => {
    const series = seriesWithColumn();
    const defs = { ...columnSettings() };
    const stored = {
      column_settings: {
        '["name","foo"]': {
          currency: "BTC",
        },
      },
    };
    const computed = getComputedSettings(defs, series, stored);
    expect(computed.column?.(series[0].data.cols[0]).currency).toEqual("BTC");
  });

  it("should find by column 'field' ID ref", () => {
    const series = seriesWithColumn({
      id: 42,
      field_ref: ["field", 42, null],
    });
    const defs = { ...columnSettings() };
    const stored = {
      column_settings: {
        '["ref",["field",42,null]]': {
          currency: "BTC",
        },
      },
    };
    const computed = getComputedSettings(defs, series, stored);
    expect(computed.column?.(series[0].data.cols[0]).currency).toEqual("BTC");
  });

  it("should find by column name if it also has a 'field-literal' ref", () => {
    const series = seriesWithColumn({
      field_ref: ["field", "foo", { "base-type": "type/Float" }],
    });
    const defs = { ...columnSettings() };
    const stored = {
      column_settings: {
        '["name","foo"]': {
          currency: "BTC",
        },
      },
    };
    const computed = getComputedSettings(defs, series, stored);
    expect(computed.column?.(series[0].data.cols[0]).currency).toEqual("BTC");
  });

  it("should find by column name if it also has an 'aggregation' ref", () => {
    const series = seriesWithColumn({
      field_ref: ["aggregation", 0],
    });
    const defs = { ...columnSettings() };
    const stored = {
      column_settings: {
        '["name","foo"]': {
          currency: "BTC",
        },
      },
    };
    const computed = getComputedSettings(defs, series, stored);
    expect(computed.column?.(series[0].data.cols[0]).currency).toEqual("BTC");
  });

  it("should set a time style but no date style for hour-of-day", () => {
    const series = seriesWithColumn({
      unit: "hour-of-day",
      base_type: "type/DateTime",
      semantic_type: undefined,
    });
    const defs = { ...columnSettings() };
    const computed = getComputedSettings(defs, series, {});
    const { time_enabled, time_style, date_style } = checkNotNull(
      computed.column?.(series[0].data.cols[0]),
    );
    expect(time_enabled).toEqual("minutes");
    expect(time_style).toEqual("h:mm A");
    expect(date_style).toEqual("");
  });

  it("should set a percentage style to a column with percentage type in its metadata", () => {
    const series = seriesWithColumn({
      semantic_type: "type/Percentage",
    });
    const defs = { ...columnSettings() };
    const computed = getComputedSettings(defs, series, {});
    const { number_style } = checkNotNull(
      computed.column?.(series[0].data.cols[0]),
    );
    expect(number_style).toBe("percent");
  });

  describe("NUMBER_COLUMN_SETTINGS", () => {
    it("should have coherent options and onChange (metabase#54728)", () => {
      const onChangeSpy = jest.fn();
      const getProps = checkNotNull(
        NUMBER_COLUMN_SETTINGS.currency_in_header?.getProps,
      );

      // Unjustified type cast. FIXME
      const { options, onChange } = getProps(
        createMockColumn(),
        {},
        onChangeSpy,
        undefined,
        jest.fn(),
      ) as {
        options: { value: boolean }[];
        onChange: (value: boolean) => void;
      };

      onChange(options[0].value);
      expect(onChangeSpy).toHaveBeenCalledWith(true);

      onChange(options[1].value);
      expect(onChangeSpy).toHaveBeenCalledWith(false);
    });

    describe("widget visibility for currency columns", () => {
      beforeAll(() => {
        registerSettingWidgets({
          select: () => null,
          radio: () => null,
          segmentedControl: () => null,
          numberInput: () => null,
        });
      });

      function getWidgetHiddenById(storedSettings: VisualizationSettings = {}) {
        const series = seriesWithColumn();
        const column = series[0].data.cols[0];
        const computedSettings = getComputedSettings(
          NUMBER_COLUMN_SETTINGS,
          column,
          storedSettings,
          { series },
        );
        const widgets = getSettingsWidgets(
          NUMBER_COLUMN_SETTINGS,
          storedSettings,
          computedSettings,
          column,
          jest.fn(),
          { series },
        );
        return Object.fromEntries(
          widgets.map((widget) => [widget.id, widget.hidden]),
        );
      }

      it("should not hide the number_style widget for a currency column", () => {
        const hiddenById = getWidgetHiddenById();
        expect(hiddenById.number_style).toBe(false);
        expect(hiddenById.currency).toBe(false);
        expect(hiddenById.currency_style).toBe(false);
        expect(hiddenById.currency_position).toBe(true);
        expect(hiddenById.currency_in_header).toBe(false);
      });

      it("should show currency position when the currency is in every table cell", () => {
        const hiddenById = getWidgetHiddenById({ currency_in_header: false });
        expect(hiddenById.currency_position).toBe(false);
      });

      it("should hide the currency widgets when the percent style is selected", () => {
        const hiddenById = getWidgetHiddenById({ number_style: "percent" });
        expect(hiddenById.number_style).toBe(false);
        expect(hiddenById.currency).toBe(true);
        expect(hiddenById.currency_style).toBe(true);
        expect(hiddenById.currency_position).toBe(true);
        expect(hiddenById.currency_in_header).toBe(true);
      });

      it("should hide duration widgets unless duration style is selected", () => {
        const hiddenById = getWidgetHiddenById();
        expect(hiddenById.duration_unit).toBe(true);
        expect(hiddenById.duration_style).toBe(true);
        expect(hiddenById.duration_precision).toBe(true);
        expect(hiddenById.decimals).toBe(false);
      });

      it("should show duration widgets and hide currency and decimals widgets when duration style is selected", () => {
        const hiddenById = getWidgetHiddenById({ number_style: "duration" });
        expect(hiddenById.duration_unit).toBe(false);
        expect(hiddenById.duration_style).toBe(false);
        expect(hiddenById.duration_precision).toBe(false);
        expect(hiddenById.decimals).toBe(true);
        expect(hiddenById.currency).toBe(true);
        expect(hiddenById.currency_style).toBe(true);
      });
    });
  });

  describe("duration style", () => {
    it("should format plain number column with stored duration settings", () => {
      const series = seriesWithColumn({
        base_type: "type/Integer",
        semantic_type: null,
      });
      const column = series[0].data.cols[0];
      const formatWith = (settings: VisualizationSettings) =>
        formatNumber(
          4_442_706_500,
          getComputedSettings(columnSettings(), series, {
            column_settings: { '["name","foo"]': settings },
          }).column?.(column),
        );

      expect(
        formatWith({ number_style: "duration", duration_unit: "millisecond" }),
      ).toBe("1,234:05:07");
      expect(
        formatWith({
          number_style: "duration",
          duration_unit: "millisecond",
          duration_style: "narrow",
          duration_precision: "millisecond",
          number_separators: ", ",
        }),
      ).toBe("51d 10h 5m 6s 500ms");
    });

    it("should default to seconds, digital style, and seconds precision", () => {
      const series = seriesWithColumn({ base_type: "type/Integer" });
      const computed = checkNotNull(
        getComputedSettings(columnSettings(), series, {
          column_settings: { '["name","foo"]': { number_style: "duration" } },
        }).column?.(series[0].data.cols[0]),
      );

      expect(computed.duration_unit).toBe("second");
      expect(computed.duration_style).toBe("digital");
      expect(computed.duration_precision).toBe("second");
    });
  });

  describe("table.columns", () => {
    it("should filter stale table column settings against current result columns (#76136)", () => {
      const series: Series = [
        createMockSingleSeries(
          {},
          {
            data: {
              cols: [
                createMockColumn({ name: "ID" }),
                createMockColumn({ name: "QUANTITY_RENAMED" }),
              ],
            },
          },
        ),
      ];

      const computed = getComputedSettings(tableColumnSettings(), series, {
        "table.columns": [
          { name: "ID", enabled: true },
          { name: "QUANTITY", enabled: false },
          { name: "QUANTITY_RENAMED", enabled: true },
        ],
      });

      expect(computed["table.columns"]).toEqual([
        { name: "ID", enabled: true },
        { name: "QUANTITY_RENAMED", enabled: true },
      ]);
    });

    it("should place new result columns in their query position instead of appending them (metabase#82476)", () => {
      const series: Series = [
        createMockSingleSeries(
          {},
          {
            data: {
              cols: [
                createMockColumn({ name: "a" }),
                createMockColumn({ name: "b" }),
                createMockColumn({ name: "z" }),
                createMockColumn({ name: "c" }),
                createMockColumn({ name: "d" }),
                createMockColumn({ name: "e" }),
              ],
            },
          },
        ),
      ];

      const computed = getComputedSettings(tableColumnSettings(), series, {
        "table.columns": [
          { name: "a", enabled: true },
          { name: "b", enabled: true },
          { name: "c", enabled: false },
          { name: "d", enabled: true },
          { name: "e", enabled: true },
        ],
      });

      expect(computed["table.columns"]).toEqual([
        { name: "a", enabled: true },
        { name: "b", enabled: true },
        { name: "z", enabled: true },
        { name: "c", enabled: false },
        { name: "d", enabled: true },
        { name: "e", enabled: true },
      ]);
    });

    it("should keep the user's column order and insert a new column after its preceding result column", () => {
      const series: Series = [
        createMockSingleSeries(
          {},
          {
            data: {
              cols: [
                createMockColumn({ name: "a" }),
                createMockColumn({ name: "b" }),
                createMockColumn({ name: "z" }),
                createMockColumn({ name: "c" }),
                createMockColumn({ name: "d" }),
              ],
            },
          },
        ),
      ];

      const computed = getComputedSettings(tableColumnSettings(), series, {
        "table.columns": [
          { name: "d", enabled: true },
          { name: "a", enabled: true },
          { name: "b", enabled: true },
          { name: "c", enabled: true },
        ],
      });

      expect(computed["table.columns"]).toEqual([
        { name: "d", enabled: true },
        { name: "a", enabled: true },
        { name: "b", enabled: true },
        { name: "z", enabled: true },
        { name: "c", enabled: true },
      ]);
    });

    it("should place a new result column first when no column precedes it and keep adjacent new columns in query order", () => {
      const series: Series = [
        createMockSingleSeries(
          {},
          {
            data: {
              cols: [
                createMockColumn({ name: "z" }),
                createMockColumn({ name: "a" }),
                createMockColumn({ name: "x" }),
                createMockColumn({ name: "y" }),
                createMockColumn({ name: "b" }),
              ],
            },
          },
        ),
      ];

      const computed = getComputedSettings(tableColumnSettings(), series, {
        "table.columns": [
          { name: "b", enabled: true },
          { name: "a", enabled: false },
        ],
      });

      expect(computed["table.columns"]).toEqual([
        { name: "z", enabled: true },
        { name: "b", enabled: true },
        { name: "a", enabled: false },
        { name: "x", enabled: true },
        { name: "y", enabled: true },
      ]);
    });

    it("should use the result column order when there are no saved column settings", () => {
      const series: Series = [
        createMockSingleSeries(
          {},
          {
            data: {
              cols: [
                createMockColumn({ name: "b" }),
                createMockColumn({ name: "a" }),
              ],
            },
          },
        ),
      ];

      const computed = getComputedSettings(tableColumnSettings(), series, {});

      expect(computed["table.columns"]).toEqual([
        { name: "b", enabled: true },
        { name: "a", enabled: true },
      ]);
    });
  });
});
