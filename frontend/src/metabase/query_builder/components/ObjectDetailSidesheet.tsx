import { useCallback, useMemo } from "react";

import { supportsImplicitActions } from "metabase/actions/utils";
import { skipToken, useListTableForeignKeysQuery } from "metabase/api";
import { DetailViewSidesheet } from "metabase/detail-view/components";
import { filterByPk } from "metabase/detail-view/utils";
import { useDispatch, useSelector } from "metabase/redux";
import {
  getApiTable,
  getIdValue,
  getRowUrl,
  getSingleResultsRow,
} from "metabase/visualizations/components/ObjectDetail/utils";
import {
  getComputedSettingsForSeries,
  getSeriesWithDisplay,
} from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";

import {
  closeObjectDetail,
  runQuestionQuery,
  viewNextObjectDetail,
  viewPreviousObjectDetail,
} from "../actions";
import { getIsObjectDetail } from "../store/mode-selectors";
import {
  getCanZoomNextRow,
  getCanZoomPreviousRow,
  getQuestion,
  getRawSeries,
  getSourceCardId,
  getTableMetadata,
  getZoomRow,
  getZoomedObjectId,
} from "../store/selectors";

export function ObjectDetailSidesheet() {
  const isObjectDetail = useSelector(getIsObjectDetail);

  if (!isObjectDetail) {
    return null;
  }

  return <ObjectDetailSidesheetInner />;
}

function ObjectDetailSidesheetInner() {
  const dispatch = useDispatch();
  const rawSeries = useSelector(getRawSeries);
  const question = useSelector(getQuestion);
  const table = useSelector(getTableMetadata);
  const sourceCardId = useSelector(getSourceCardId);
  const zoomedObjectId = useSelector(getZoomedObjectId);
  const zoomRow = useSelector(getZoomRow);
  const canZoomPreviousRow = useSelector(getCanZoomPreviousRow);
  const canZoomNextRow = useSelector(getCanZoomNextRow);

  const { data: tableForeignKeys } = useListTableForeignKeysQuery(
    table && typeof table.id === "number" ? table.id : skipToken,
  );

  const data = useMemo(() => {
    const first = rawSeries?.[0];
    if (!first) {
      return undefined;
    }
    // Force "object" display so settings resolve the object-detail column config.
    const series = getSeriesWithDisplay([first], "object");
    return { series, settings: getComputedSettingsForSeries(series) };
  }, [rawSeries]);

  const datasetData = data?.series[0].data;
  const columns = datasetData?.cols;
  const isZooming = zoomedObjectId != null;
  const zoomedRowID = isZooming
    ? zoomedObjectId
    : datasetData
      ? getIdValue({
          data: datasetData,
          tableId: typeof table?.id === "number" ? table.id : undefined,
          cardId: sourceCardId,
        })
      : null;

  const filteredQuery = useMemo(() => {
    if (columns == null || zoomedRowID == null || question == null) {
      return undefined;
    }
    const query = question.query();
    return filterByPk(
      query,
      columns.map((column) => Lib.fromLegacyColumn(query, -1, column)),
      zoomedRowID,
    );
  }, [columns, zoomedRowID, question]);

  const onViewPrevious = useCallback(
    () => dispatch(viewPreviousObjectDetail()),
    [dispatch],
  );
  const onViewNext = useCallback(
    () => dispatch(viewNextObjectDetail()),
    [dispatch],
  );
  const onClose = useCallback(() => dispatch(closeObjectDetail()), [dispatch]);
  const onActionSuccess = useCallback(
    () => dispatch(runQuestionQuery()),
    [dispatch],
  );

  if (
    data == null ||
    datasetData == null ||
    columns == null ||
    zoomedRowID == null ||
    question == null
  ) {
    return null;
  }

  const { settings } = data;
  const zoomedRow = isZooming ? zoomRow : getSingleResultsRow(datasetData);
  const canZoom = isZooming && !!zoomedRow;
  const apiTable = getApiTable(table);
  const columnsSettings = columns.map(
    (column) => settings?.column_settings?.[getColumnKey(column)],
  );
  const showImplicitActions = Boolean(
    question.canWrite() &&
    question.type() === "model" &&
    supportsImplicitActions(question.query()),
  );

  return (
    <DetailViewSidesheet
      columnSettings={settings?.["table.columns"]}
      columns={columns}
      columnsSettings={columnsSettings}
      query={filteredQuery}
      row={zoomedRow}
      rowId={zoomedRowID}
      modelId={showImplicitActions ? sourceCardId : null}
      showImplicitActions={showImplicitActions}
      showNav={Boolean(canZoom && (canZoomNextRow || canZoomPreviousRow))}
      table={apiTable}
      tableForeignKeys={tableForeignKeys}
      url={getRowUrl(question, columns, apiTable, zoomedRowID)}
      onActionSuccess={onActionSuccess}
      onClose={onClose}
      onNextClick={canZoomNextRow ? onViewNext : undefined}
      onPreviousClick={canZoomPreviousRow ? onViewPrevious : undefined}
    />
  );
}
