import { createContext, useContext, useMemo, useState } from "react";

import { useIsCreateBesideChart } from "metabase/common/metrics/definition-prototype";
import { getPrimarySourceMetadata } from "metabase/querying/common/utils";
import { NotebookProvider } from "metabase/querying/notebook/components/Notebook/context";
import {
  NotebookCell,
  NotebookCellItem,
} from "metabase/querying/notebook/components/NotebookCell";
import { NotebookDataPicker } from "metabase/querying/notebook/components/NotebookDataPicker";
import { DataPickerTarget } from "metabase/querying/notebook/components/NotebookDataPicker/DataPickerTarget";
import * as Lib from "metabase-lib";
import { STRUCTURED_QUERY_TEMPLATE } from "metabase-lib/v1/queries/templates";
import type { DatabaseId, TableId } from "metabase-types/api";

import S from "./NotebookTablePicker.module.css";

/**
 * V8 beside chart: on while the panel's column is still widening. The table
 * list waits for it, since it opens where the field was and doesn't follow it.
 */
export const PanelResizingContext = createContext(false);

const STAGE_INDEX = -1;
const COLOR = "background_surface-brand-strong";

/** V8 notebook picker: a question's Data step, for the tables of one database. */
export function NotebookTablePicker({
  databaseId,
  provider,
  query,
  onTablePicked,
}: {
  databaseId: DatabaseId;
  provider: Lib.MetadataProvider;
  /** Null until a table is picked. */
  query: Lib.Query | null;
  onTablePicked: (tableId: TableId) => void;
}) {
  const isBesideChart = useIsCreateBesideChart();
  const isResizing = useContext(PanelResizingContext);
  const table = query
    ? (getPrimarySourceMetadata(query) ?? undefined)
    : undefined;
  const [isOpened, setIsOpened] = useState(table == null);
  // The picker reads its database from the query, so it needs one before a table is picked.
  const emptyQuery = useMemo(
    () =>
      Lib.fromJsQuery(provider, {
        ...STRUCTURED_QUERY_TEMPLATE,
        database: databaseId,
      }),
    [provider, databaseId],
  );

  return (
    <NotebookProvider modelsFilterList={["table"]}>
      <NotebookCell
        color={COLOR}
        className={isBesideChart ? S.cellBesideChart : undefined}
      >
        {isOpened || !query || !table ? (
          <NotebookDataPicker
            // Mounted again once the column stops, so the field takes focus and the list opens then.
            key={isResizing ? "resizing" : "ready"}
            title="Pick a table"
            searchPlaceholder="Select a table where the measure will be saved"
            query={query ?? emptyQuery}
            stageIndex={STAGE_INDEX}
            table={table}
            canChangeDatabase={false}
            hasMetrics={false}
            isDisabled={false}
            isOpened={isOpened && !isResizing}
            setIsOpened={setIsOpened}
            onChange={(picked, pickedProvider) => {
              const tableId = Lib.primarySourceTableId(
                Lib.queryFromTableOrCardMetadata(pickedProvider, picked),
              );
              if (tableId != null) {
                onTablePicked(tableId);
              }
            }}
            columnPicker={null}
            miniPickerClassName={
              isBesideChart ? S.dropdownBesideChart : S.dropdown
            }
          />
        ) : (
          <NotebookCellItem color={COLOR} containerStyle={{ padding: 0 }}>
            <DataPickerTarget
              table={table}
              query={query}
              stageIndex={STAGE_INDEX}
              setIsOpened={setIsOpened}
            />
          </NotebookCellItem>
        )}
      </NotebookCell>
    </NotebookProvider>
  );
}
