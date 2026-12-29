import _ from "underscore";

import type { JsMetadata } from "metabase-lib";
import type { CardQueryMetadata, Field } from "metabase-types/api";

/**
 * Indexes a `query_metadata` response the way Lib reads it. Like the app, it leaves out hidden tables
 * and sensitive fields. Columns of a joined table are available only when the response has the table.
 */
export function toJsMetadata({
  databases,
  tables,
  fields,
  cards,
}: CardQueryMetadata): JsMetadata {
  const [hiddenTables, visibleTables] = _.partition(
    tables,
    ({ data_layer }) => data_layer === "hidden",
  );
  const hiddenTableIds = new Set(hiddenTables.map(({ id }) => id));
  const isVisibleField = ({ table_id, visibility_type }: Field) =>
    !hiddenTableIds.has(table_id) && visibility_type !== "sensitive";
  const tableFields = tables.flatMap(({ fields = [] }) => fields);
  const targetFields = tableFields.flatMap(({ target }) => target ?? []);

  const metadata: unknown = {
    databases: _.indexBy(databases, "id"),
    tables: _.indexBy(visibleTables, "id"),
    // the last one wins, and a target has less than the same field in its table
    fields: _.indexBy(
      [...targetFields, ...fields, ...tableFields].filter(isVisibleField),
      "id",
    ),
    // Lib reads metrics from the cards
    questions: _.indexBy(
      [...tables.flatMap(({ metrics = [] }) => metrics), ...cards],
      "id",
    ),
    segments: _.indexBy(
      tables.flatMap(({ segments = [] }) => segments),
      "id",
    ),
    measures: _.indexBy(
      tables.flatMap(({ measures = [] }) => measures),
      "id",
    ),
  };
  // JsMetadata is opaque, so only a cast can make one. The spec checks it against the app's metadata.
  return metadata as JsMetadata;
}
