import type { ComboboxItem } from "metabase/ui";
import * as Lib from "metabase-lib";
import type {
  CardId,
  DatasetColumn,
  Field,
  FieldValue,
  NormalizedField,
  Table,
} from "metabase-types/api";

const STAGE_INDEX = -1;

export function getFieldOption([value, label]: FieldValue): ComboboxItem {
  return {
    value: String(value),
    label: String(label ?? value),
  };
}

export function getFieldOptions(fieldValues: FieldValue[]): ComboboxItem[] {
  return fieldValues.filter(([value]) => value != null).map(getFieldOption);
}

type LegacyColumn = DatasetColumn | NormalizedField | Field;

type QueryAndColumn = { query: Lib.Query; column: Lib.ColumnMetadata };

export const getQueryAndColumns = (
  metadataProvider: Lib.MetadataProvider,
  table: Pick<Table, "id" | "db_id"> | undefined,
  fields: LegacyColumn[],
): Map<LegacyColumn, QueryAndColumn> => {
  if (table === undefined) {
    return new Map();
  }

  const tableMetadata = Lib.tableOrCardMetadata(metadataProvider, table.id);

  if (tableMetadata === null) {
    return new Map();
  }

  const query = Lib.queryFromTableOrCardMetadata(
    metadataProvider,
    tableMetadata,
  );

  return new Map(
    fields.map((field): [LegacyColumn, QueryAndColumn] => [
      field,
      { query, column: Lib.fromLegacyColumn(query, STAGE_INDEX, field) },
    ]),
  );
};

export const getCardQuery = (
  metadataProvider: Lib.MetadataProvider,
  cardId: CardId,
): Lib.Query | undefined => {
  const cardMetadata = Lib.cardMetadata(metadataProvider, cardId);
  if (cardMetadata == null) {
    return undefined;
  }
  return Lib.queryFromTableOrCardMetadata(metadataProvider, cardMetadata);
};

export const getPrimarySourceMetadata = (
  query: Lib.Query,
): Lib.TableMetadata | Lib.CardMetadata | null => {
  const tableId = Lib.primarySourceTableId(query);
  if (tableId != null) {
    return Lib.tableMetadata(query, tableId);
  }
  const cardId = Lib.primarySourceCardId(query);
  if (cardId != null) {
    return Lib.cardMetadata(query, cardId);
  }
  return null;
};

export const hasPrimarySource = (query: Lib.Query): boolean =>
  Lib.primarySourceTableId(query) != null ||
  Lib.primarySourceCardId(query) != null;
