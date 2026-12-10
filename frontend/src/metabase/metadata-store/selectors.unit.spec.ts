import { createMockSettingsState, createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import type { EntitiesState } from "metabase/redux/store";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  createMockCard,
  createMockColumn,
  createMockDatabase,
  createMockField,
  createMockForeignKey,
  createMockSegment,
  createMockSettings,
  createMockTable,
} from "metabase-types/api/mocks";
import {
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  type CardMetadataOverrides,
  getMetadata,
  getShallowTableFieldIds,
  getShallowTableForeignKeys,
  withCardMetadataOverrides,
} from "./selectors";

function setup() {
  const sampleDatabase = createSampleDatabase();

  const databases = [
    sampleDatabase,
    createMockDatabase({ id: 2, name: "DB 2" }),
  ];

  const segments = [
    createMockSegment({ id: 1, name: "Segment 1" }),
    createMockSegment({ id: 2, name: "Segment 2" }),
  ];

  const settings = createMockSettings();

  const state = createMockState({
    entities: createMockEntitiesState({
      databases,
      segments,
    }),
    settings: createMockSettingsState(settings),
  });

  const metadata = getMetadata(state);

  return { metadata, sampleDatabase, segments, settings };
}

describe("getMetadata", () => {
  it("should give metabase-lib store databases, tables and fields", () => {
    const { metadata, sampleDatabase } = setup();
    const sampleDatabaseTables = checkNotNull(sampleDatabase.tables);
    const provider = Lib.metadataProvider(sampleDatabase.id, metadata);

    expect(
      Lib.databaseMetadata(Lib.metadataProvider(2, metadata)),
    ).not.toBeNull();
    sampleDatabaseTables.forEach((table) => {
      expect(Lib.tableMetadata(provider, table.id)).not.toBeNull();
      checkNotNull(table.fields).forEach((field) => {
        expect(Lib.fieldMetadata(provider, Number(field.id))).not.toBeNull();
      });
    });
  });
});

describe("withCardMetadataOverrides", () => {
  const CARD_ID = 98;
  const column = (name: string) =>
    createMockColumn({
      name,
      display_name: name,
      base_type: "type/Integer",
      effective_type: "type/Integer",
      field_ref: ["field", name, { "base-type": "type/Integer" }],
      source: "native",
    });
  const storedCard = createMockCard({
    id: CARD_ID,
    name: "Live",
    database_id: SAMPLE_DB_ID,
    result_metadata: [column("ID"), column("TOTAL"), column("TAX")],
  });
  const overrides: CardMetadataOverrides = [
    {
      ...storedCard,
      name: "Frozen",
      result_metadata: [column("ID"), column("TOTAL")],
    },
  ];
  const metadata = getMetadata(
    createMockState({
      entities: createMockEntitiesState({
        databases: [createSampleDatabase()],
        questions: [storedCard],
        // The virtual table of the card, with the live columns. Its ids are strings in the store.
        tables: [
          createMockTable({
            // The type allows only number ids
            id: `card__${CARD_ID}` as unknown as number,
            db_id: SAMPLE_DB_ID,
            fields: [column("ID"), column("TOTAL"), column("TAX")].map(
              (col, index) =>
                createMockField({
                  ...col,
                  // The type allows only number ids
                  id: `card__${CARD_ID}:${index}` as unknown as number,
                  // The type allows only number ids
                  table_id: `card__${CARD_ID}` as unknown as number,
                }),
            ),
          }),
        ],
      }),
      settings: createMockSettingsState(createMockSettings()),
    }),
  );

  const cardColumns = (cards: CardMetadataOverrides | null) => {
    const provider = Lib.metadataProvider(
      SAMPLE_DB_ID,
      withCardMetadataOverrides(metadata, cards),
    );
    const card = checkNotNull(Lib.cardMetadata(provider, CARD_ID));
    const query = Lib.queryFromTableOrCardMetadata(provider, card);
    return {
      name: Lib.displayInfo(query, -1, card).displayName,
      columns: Lib.returnedColumns(query, -1).map(
        (col) => Lib.displayInfo(query, -1, col).name,
      ),
    };
  };

  it("gives a card the name and the columns of its override", () => {
    expect(cardColumns(overrides)).toEqual({
      name: "Frozen",
      columns: ["ID", "TOTAL"],
    });
  });

  it("leaves the stored card as it is without overrides", () => {
    expect(cardColumns(null)).toEqual({
      name: "Live",
      columns: ["ID", "TOTAL", "TAX"],
    });
  });

  it("returns one metadata object for the same metadata and overrides", () => {
    expect(withCardMetadataOverrides(metadata, overrides)).toBe(
      withCardMetadataOverrides(metadata, overrides),
    );
    expect(withCardMetadataOverrides(metadata, null)).toBe(metadata);
  });
});

describe("table relations", () => {
  const TABLE_ID = 1;
  const CONNECTED_TABLE_ID = 2;
  const HIDDEN_TABLE_ID = 3;

  const entities = createMockEntitiesState({
    tables: [
      createMockTable({
        id: TABLE_ID,
        fields: [
          createMockField({ id: 10, table_id: TABLE_ID }),
          createMockField({
            id: 11,
            table_id: TABLE_ID,
            visibility_type: "sensitive",
          }),
        ],
        fks: [
          createMockForeignKey({
            origin_id: 20,
            origin: createMockField({ id: 20, table_id: CONNECTED_TABLE_ID }),
          }),
          createMockForeignKey({
            origin_id: 30,
            origin: createMockField({ id: 30, table_id: HIDDEN_TABLE_ID }),
          }),
        ],
      }),
      createMockTable({ id: CONNECTED_TABLE_ID, fks: undefined }),
      createMockTable({
        id: HIDDEN_TABLE_ID,
        data_layer: "hidden",
      }),
    ],
  });

  // A field updated on its own drops the table's `original_fields`, which
  // leaves only the table's field ids to resolve.
  const entitiesWithoutOriginalFields: EntitiesState = {
    ...entities,
    tables: {
      ...entities.tables,
      [TABLE_ID]: { ...entities.tables[TABLE_ID], original_fields: undefined },
    },
  };

  describe("getShallowTableFieldIds", () => {
    it("should list every original field, sensitive ones included", () => {
      const state = createMockState({ entities });

      expect(getShallowTableFieldIds(state, TABLE_ID)).toEqual([10, 11]);
    });

    it("should list only visible fields without original fields", () => {
      const state = createMockState({
        entities: entitiesWithoutOriginalFields,
      });

      expect(getShallowTableFieldIds(state, TABLE_ID)).toEqual([10]);
    });

    it("should list nothing for hidden table", () => {
      const state = createMockState({ entities });

      expect(getShallowTableFieldIds(state, HIDDEN_TABLE_ID)).toEqual([]);
    });

    it("should return the same array until the table or its fields change", () => {
      const state = createMockState({ entities });
      const nextState = createMockState({ entities });

      expect(getShallowTableFieldIds(nextState, TABLE_ID)).toBe(
        getShallowTableFieldIds(state, TABLE_ID),
      );
    });
  });

  describe("getShallowTableForeignKeys", () => {
    it("should keep only foreign keys from visible tables", () => {
      const state = createMockState({ entities });
      const foreignKeys = getShallowTableForeignKeys(state, TABLE_ID);

      expect(foreignKeys?.map((foreignKey) => foreignKey.origin_id)).toEqual([
        20,
      ]);
      expect(foreignKeys?.[0].origin).toMatchObject({
        id: 20,
        table_id: CONNECTED_TABLE_ID,
      });
    });

    it("should be undefined before foreign keys load", () => {
      const state = createMockState({ entities });

      expect(
        getShallowTableForeignKeys(state, CONNECTED_TABLE_ID),
      ).toBeUndefined();
    });
  });
});
