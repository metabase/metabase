import { createMockMetadata } from "__support__/metadata";
import * as LibAnalysis from "metabase-lib/analysis";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type {
  ProductAnalysisCounting,
  ProductAnalyticsKind,
} from "metabase-types/api";
import {
  ORDERS_ID,
  PRODUCTS_ID,
  createProductsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { createNewAnalysis } from "./new-analysis";
import { getRoleColumnChanges } from "./role-column-changes";
import {
  ANALYSIS_DATABASE_FEATURES,
  getColumnUniqueKey,
  getTableQuery,
} from "./test-utils";

const EVENT_TABLE = createProductsTable({
  entity_type: "entity/EventTable",
  event_settings: {
    "columns.timestamp": "CREATED_AT",
    "columns.person": "ID",
    "columns.session": "EAN",
  },
});

/** A database that the queries of every kind can be built on. */
const PROVIDER = createMetadataProvider({
  metadata: createMockMetadata({
    databases: [
      createSampleDatabase({
        features: ANALYSIS_DATABASE_FEATURES,
        tables: [EVENT_TABLE],
      }),
    ],
  }),
});

const EVENT_QUERY = getTableQuery(PROVIDER, PRODUCTS_ID);

const VENDOR = getColumnUniqueKey(EVENT_QUERY, "VENDOR");
const CATEGORY = getColumnUniqueKey(EVENT_QUERY, "CATEGORY");

/** Keys of another table's columns, as deleted ones would be. */
const ORDERS_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);
const DELETED_PERSON = getColumnUniqueKey(ORDERS_QUERY, "USER_ID");
const DELETED_TIMESTAMP = getColumnUniqueKey(ORDERS_QUERY, "TAX");

const NO_SESSION_TABLE = createProductsTable({
  ...EVENT_TABLE,
  event_settings: { ...EVENT_TABLE.event_settings, "columns.session": null },
});

const getChanges = (
  kind: ProductAnalyticsKind,
  changes: LibAnalysis.AnalysisChanges,
  table = EVENT_TABLE,
) =>
  getRoleColumnChanges({
    analysis: LibAnalysis.updateAnalysis(
      createNewAnalysis(kind, PRODUCTS_ID, PROVIDER),
      changes,
    ),
    eventQuery: EVENT_QUERY,
    table,
  });

describe.each<ProductAnalyticsKind>(["habit", "cohorts"])(
  "getRoleColumnChanges for %s",
  (kind) => {
    it("has none when the analysis uses the table's columns", () => {
      expect(getChanges(kind, {})).toEqual([]);
    });

    it("has only the column that differs", () => {
      expect(getChanges(kind, { "columns.person": VENDOR })).toEqual([
        {
          key: "columns.person",
          analysisColumnKey: VENDOR,
          analysisColumnName: "Vendor",
          tableColumnKey: getColumnUniqueKey(EVENT_QUERY, "ID"),
          tableColumnName: "ID",
        },
      ]);
    });

    it("has deleted columns, without which the query can't be built", () => {
      expect(
        getChanges(kind, {
          "columns.person": DELETED_PERSON,
          "columns.timestamp": DELETED_TIMESTAMP,
        }).map(({ key, analysisColumnName }) => [key, analysisColumnName]),
      ).toEqual([
        ["columns.person", null],
        ["columns.timestamp", null],
      ]);
    });
  },
);

describe("getRoleColumnChanges for lifecycle", () => {
  const getChangedKeys = (
    changes: LibAnalysis.AnalysisChanges<"lifecycle">,
    table = EVENT_TABLE,
  ) => getChanges("lifecycle", changes, table).map(({ key }) => key);

  it("leaves out a session column that the query doesn't use", () => {
    expect(getChangedKeys({ "columns.session": CATEGORY })).toEqual([]);
  });

  // Sessions and events are counted per person, so each needs the person column.
  it.each<{ counting: ProductAnalysisCounting; changedKeys: string[] }>([
    { counting: "person", changedKeys: ["columns.person"] },
    { counting: "session", changedKeys: ["columns.person", "columns.session"] },
    { counting: "event", changedKeys: ["columns.person"] },
  ])(
    "has only the columns that the query uses to count by $counting",
    ({ counting, changedKeys }) => {
      expect(
        getChangedKeys({
          counting,
          "columns.person": VENDOR,
          "columns.session": CATEGORY,
        }),
      ).toEqual(changedKeys);
    },
  );

  it("leaves out an unused column when a used one is deleted", () => {
    expect(
      getChangedKeys({
        "columns.person": DELETED_PERSON,
        "columns.session": CATEGORY,
      }),
    ).toEqual(["columns.person"]);
  });

  it("leaves out a session column that only the table has when the query doesn't use it", () => {
    expect(getChangedKeys({ "columns.session": null })).toEqual([]);
  });

  it("has a session column that only the table has when the query needs one", () => {
    expect(
      getChanges("lifecycle", { counting: "session", "columns.session": null }),
    ).toMatchObject([{ key: "columns.session", analysisColumnKey: null }]);
  });

  it("leaves out a session column that the table no longer has", () => {
    expect(
      getChangedKeys(
        {
          counting: "session",
          "columns.person": VENDOR,
          "columns.session": CATEGORY,
        },
        NO_SESSION_TABLE,
      ),
    ).toEqual(["columns.person"]);
  });
});
