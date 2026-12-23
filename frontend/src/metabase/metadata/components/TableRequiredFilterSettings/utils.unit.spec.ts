import { createMockMetadata } from "__support__/metadata";
import type { RelativeDatePickerValue } from "metabase/querying/common/types";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type {
  DatabaseId,
  Field,
  FieldId,
  TableId,
  TableRequiredFilterDefault,
} from "metabase-types/api";
import {
  createMockDatabase,
  createMockField,
  createMockTable,
} from "metabase-types/api/mocks";

import {
  getDefaultValueDisplayName,
  getPickerValue,
  getRequiredFieldState,
  getStoredDefault,
  getStoredFilterDefault,
  getTableFieldQueryContext,
} from "./utils";

function createTestQueryContext() {
  const tableId: TableId = 1;
  const dbId: DatabaseId = 1;
  const mockField = (
    id: FieldId,
    displayName: string,
    effectiveType: Field["effective_type"],
    opts?: Partial<Field>,
  ) =>
    createMockField({
      id,
      table_id: tableId,
      name: displayName.toUpperCase().replace(/\s+/g, "_"),
      display_name: displayName,
      base_type: effectiveType,
      effective_type: effectiveType,
      ...opts,
    });

  const createdAtField = mockField(10, "Created At", "type/DateTime");
  const nameField = mockField(11, "Name", "type/Text");
  const totalField = mockField(12, "Total", "type/Float");
  const activeField = mockField(13, "Active", "type/Boolean");
  const opensAtField = mockField(14, "Opens At", "type/Time");
  const latitudeField = mockField(15, "Latitude", "type/Float", {
    semantic_type: "type/Latitude",
  });
  const longitudeField = mockField(16, "Longitude", "type/Float", {
    semantic_type: "type/Longitude",
  });

  const table = createMockTable({
    id: tableId,
    db_id: dbId,
    fields: [
      createdAtField,
      nameField,
      totalField,
      activeField,
      opensAtField,
      latitudeField,
      longitudeField,
    ],
  });
  const database = createMockDatabase({ id: dbId, tables: [table] });
  const metadata = createMockMetadata({ databases: [database] });
  const metadataProvider = Lib.metadataProvider(dbId, metadata);

  const getContext = (field: typeof nameField) =>
    checkNotNull(getTableFieldQueryContext(table, field, metadataProvider));

  return {
    table,
    metadataProvider,
    fields: {
      createdAtField,
      nameField,
      totalField,
      activeField,
      opensAtField,
      latitudeField,
      longitudeField,
    },
    getContext,
  };
}

describe("TableRequiredFilterSettings utils", () => {
  describe("getPickerValue and getStoredDefault", () => {
    it.each<TableRequiredFilterDefault>([
      { type: "filter", operator: "time-interval", args: [-30, "day"] },
      {
        type: "filter",
        operator: "time-interval",
        args: [-3, "month"],
        options: { "include-current": true },
      },
      {
        type: "filter",
        operator: "relative-time-interval",
        args: [-2, "week", -1, "year"],
      },
    ])("keeps the stored default %j through the picker", (storedDefault) => {
      const { fields, getContext } = createTestQueryContext();
      const pickerValue = getPickerValue(
        storedDefault,
        getContext(fields.createdAtField),
      );

      expect(pickerValue).toBeDefined();
      expect(pickerValue && getStoredDefault(pickerValue)).toEqual(
        storedDefault,
      );
    });

    it.each<TableRequiredFilterDefault>([
      { type: "filter", operator: "time-interval", args: [-30, "second"] },
      {
        type: "filter",
        operator: "relative-time-interval",
        args: [-30, "day", -10, "second"],
      },
      { type: "filter", operator: ">", args: [100] },
      { type: "filter", operator: "not-null", args: [] },
    ])(
      "returns undefined from getPickerValue when unit or operator is unsupported (%j)",
      (storedDefault) => {
        const { fields, getContext } = createTestQueryContext();
        expect(
          getPickerValue(storedDefault, getContext(fields.createdAtField)),
        ).toBeUndefined();
      },
    );

    it("leaves include-current out of a default with an offset", () => {
      const pickerValue: RelativeDatePickerValue = {
        type: "relative",
        value: -30,
        unit: "day",
        offsetValue: -7,
        offsetUnit: "day",
        options: { includeCurrent: true },
      };

      expect(getStoredDefault(pickerValue)).toEqual({
        type: "filter",
        operator: "relative-time-interval",
        args: [-30, "day", -7, "day"],
      });
    });
  });

  describe("getStoredFilterDefault", () => {
    it("extracts string, number, boolean, time, and nullity defaults", () => {
      const { fields, getContext } = createTestQueryContext();

      const nameCtx = getContext(fields.nameField);
      expect(
        getStoredFilterDefault(
          nameCtx.query,
          0,
          Lib.stringFilterClause({
            operator: "contains",
            column: nameCtx.column,
            values: ["vip"],
            options: { caseSensitive: false },
          }),
        ),
      ).toEqual({
        type: "filter",
        operator: "contains",
        args: ["vip"],
        options: { "case-sensitive": false },
      });

      expect(
        getStoredFilterDefault(
          nameCtx.query,
          0,
          Lib.stringFilterClause({
            operator: "=",
            column: nameCtx.column,
            values: ["alpha", "beta"],
            options: {},
          }),
        ),
      ).toEqual({
        type: "filter",
        operator: "in",
        args: ["alpha", "beta"],
      });

      expect(
        getStoredFilterDefault(
          nameCtx.query,
          0,
          Lib.stringFilterClause({
            operator: "is-empty",
            column: nameCtx.column,
            values: [],
            options: {},
          }),
        ),
      ).toEqual({
        type: "filter",
        operator: "is-empty",
        args: [],
      });

      const totalCtx = getContext(fields.totalField);
      expect(
        getStoredFilterDefault(
          totalCtx.query,
          0,
          Lib.numberFilterClause({
            operator: ">",
            column: totalCtx.column,
            values: [100],
          }),
        ),
      ).toEqual({
        type: "filter",
        operator: ">",
        args: [100],
      });

      expect(
        getStoredFilterDefault(
          totalCtx.query,
          0,
          Lib.numberFilterClause({
            operator: "between",
            column: totalCtx.column,
            values: [10, 50],
          }),
        ),
      ).toEqual({
        type: "filter",
        operator: "between",
        args: [10, 50],
      });

      const activeCtx = getContext(fields.activeField);
      expect(
        getStoredFilterDefault(
          activeCtx.query,
          0,
          Lib.booleanFilterClause({
            operator: "=",
            column: activeCtx.column,
            values: [true],
          }),
        ),
      ).toEqual({
        type: "filter",
        operator: "=",
        args: [true],
      });

      const opensAtCtx = getContext(fields.opensAtField);
      expect(
        getStoredFilterDefault(
          opensAtCtx.query,
          0,
          Lib.timeFilterClause({
            operator: ">",
            column: opensAtCtx.column,
            values: [new Date(2024, 0, 1, 9, 30, 0)],
          }),
        ),
      ).toEqual({
        type: "filter",
        operator: ">",
        args: ["09:30"],
      });

      expect(
        getStoredFilterDefault(
          totalCtx.query,
          0,
          Lib.defaultFilterClause({
            operator: "not-null",
            column: totalCtx.column,
          }),
        ),
      ).toEqual({
        type: "filter",
        operator: "not-null",
        args: [],
      });
    });

    it("rejects multi-column inside clauses, BigInt values, and invalid operator/type combos via Lib", () => {
      const { fields, getContext } = createTestQueryContext();

      const latCtx = getContext(fields.latitudeField);
      const lonCtx = getContext(fields.longitudeField);
      expect(
        getStoredFilterDefault(
          latCtx.query,
          0,
          Lib.coordinateFilterClause({
            operator: "inside",
            column: latCtx.column,
            longitudeColumn: lonCtx.column,
            values: [40, -75, 30, -70],
          }),
        ),
      ).toBeNull();

      const totalCtx = getContext(fields.totalField);
      expect(
        getStoredFilterDefault(
          totalCtx.query,
          0,
          Lib.numberFilterClause({
            operator: "=",
            column: totalCtx.column,
            values: [BigInt("9007199254740993")],
          }),
        ),
      ).toBeNull();

      expect(
        getStoredFilterDefault(
          totalCtx.query,
          0,
          Lib.expressionClause("contains", [totalCtx.column, "vip"]),
        ),
      ).toBeNull();

      expect(
        getStoredFilterDefault(
          totalCtx.query,
          0,
          Lib.expressionClause("=", [totalCtx.column, "not-a-number"]),
        ),
      ).toBeNull();

      const activeCtx = getContext(fields.activeField);
      expect(
        getStoredFilterDefault(
          activeCtx.query,
          0,
          Lib.expressionClause("=", [activeCtx.column, true, false]),
        ),
      ).toBeNull();
    });
  });

  describe("getDefaultValueDisplayName", () => {
    it.each<[TableRequiredFilterDefault, string]>([
      [
        { type: "filter", operator: "time-interval", args: [-30, "second"] },
        "Created At is in the previous 30 seconds",
      ],
      [
        {
          type: "filter",
          operator: "time-interval",
          args: [-500, "millisecond"],
          options: { "include-current": true },
        },
        "Created At is in the previous 500 milliseconds or this millisecond",
      ],
      [
        {
          type: "filter",
          operator: "relative-time-interval",
          args: [-5, "day", -10, "second"],
        },
        "Created At is in the previous 5 days, starting 10 seconds ago",
      ],
      [
        { type: "filter", operator: "time-interval", args: [0, "second"] },
        "Created At is this second",
      ],
    ])("formats relative-date default %j as %s", (storedDefault, expected) => {
      const { fields, getContext } = createTestQueryContext();
      expect(
        getDefaultValueDisplayName(
          storedDefault,
          getContext(fields.createdAtField),
        ),
      ).toBe(expected);
    });

    it("formats non-date filter defaults using metabase-lib displayInfo when context is provided", () => {
      const { fields, getContext } = createTestQueryContext();

      expect(
        getDefaultValueDisplayName(
          {
            type: "filter",
            operator: "contains",
            args: ["vip"],
            options: { "case-sensitive": false },
          },
          getContext(fields.nameField),
        ),
      ).toBe("Name contains vip");

      expect(
        getDefaultValueDisplayName(
          { type: "filter", operator: ">", args: [100] },
          getContext(fields.totalField),
        ),
      ).toBe("Total is greater than 100");

      expect(
        getDefaultValueDisplayName(
          { type: "filter", operator: "=", args: [true] },
          getContext(fields.activeField),
        ),
      ).toBe("Active is true");

      expect(
        getDefaultValueDisplayName(
          { type: "filter", operator: "not-null", args: [] },
          getContext(fields.totalField),
        ),
      ).toBe("Total is not empty");
    });

    it("returns 'Unavailable default' when context is missing, default is incompatible, or stored shape is malformed", () => {
      const { fields, getContext } = createTestQueryContext();

      expect(
        getDefaultValueDisplayName({
          type: "filter",
          operator: ">",
          args: [100],
        }),
      ).toBe("Unavailable default");

      expect(
        getDefaultValueDisplayName({
          type: "filter",
          operator: "not-null",
          args: [],
        }),
      ).toBe("Unavailable default");

      expect(
        getDefaultValueDisplayName(
          {
            type: "filter",
            operator: "contains",
            args: ["vip"],
          },
          getContext(fields.totalField),
        ),
      ).toBe("Unavailable default");

      const legacyDefault: TableRequiredFilterDefault = {
        type: "filter",
        operator: "time-interval",
        args: [-30, "day"],
      };
      Reflect.deleteProperty(legacyDefault, "operator");
      Reflect.deleteProperty(legacyDefault, "args");

      expect(getDefaultValueDisplayName(legacyDefault)).toBe(
        "Unavailable default",
      );
      expect(
        getDefaultValueDisplayName(legacyDefault, getContext(fields.nameField)),
      ).toBe("Unavailable default");
      expect(
        getPickerValue(legacyDefault, getContext(fields.createdAtField)),
      ).toBeUndefined();
    });
  });

  describe("getRequiredFieldState", () => {
    const activeField = createMockField({ id: 1, active: true });
    const inactiveField = createMockField({ id: 2, active: false });
    const retiredField = createMockField({
      id: 3,
      active: true,
      visibility_type: "retired",
    });

    it("distinguishes loading, error, on, off, and none states", () => {
      expect(
        getRequiredFieldState(
          createMockTable({ required_filter_field_id: null }),
        ),
      ).toEqual({ type: "none" });

      expect(
        getRequiredFieldState(
          createMockTable({
            fields: [activeField],
            required_filter_field_id: activeField.id,
          }),
        ),
      ).toEqual({ type: "on", field: activeField });

      expect(
        getRequiredFieldState(
          createMockTable({
            fields: [retiredField],
            required_filter_field_id: retiredField.id,
          }),
        ),
      ).toEqual({ type: "off", field: retiredField, reason: "retired" });

      expect(
        getRequiredFieldState(
          createMockTable({
            fields: [activeField],
            required_filter_field_id: inactiveField.id,
          }),
          {},
        ),
      ).toEqual({ type: "loading" });

      const loadError = new Error("boom");
      expect(
        getRequiredFieldState(
          createMockTable({
            fields: [activeField],
            required_filter_field_id: inactiveField.id,
          }),
          { error: loadError },
        ),
      ).toEqual({ type: "error", error: loadError });

      expect(
        getRequiredFieldState(
          createMockTable({
            fields: [activeField],
            required_filter_field_id: inactiveField.id,
          }),
          { data: inactiveField },
        ),
      ).toEqual({ type: "off", field: inactiveField, reason: "inactive" });
    });
  });
});
