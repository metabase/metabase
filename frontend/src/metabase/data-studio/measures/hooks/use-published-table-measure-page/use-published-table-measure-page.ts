import { useCallback, useMemo } from "react";
import { t } from "ttag";

import {
  skipToken,
  useGetMeasureQuery,
  useUpdateMeasureMutation,
} from "metabase/api";
import { useLoadTableWithMetadata } from "metabase/common/data-studio/hooks/use-load-table-with-metadata";
import { useToast } from "metabase/common/hooks/use-toast";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";

import type { MeasureTabUrls } from "../../types";

type PublishedTableMeasurePageParams = {
  tableId: string;
  measureId: string;
};

export function usePublishedTableMeasurePage(
  params: Partial<PublishedTableMeasurePageParams>,
) {
  const navigate = useNavigate();
  const [sendToast] = useToast();
  const [updateMeasure] = useUpdateMeasureMutation();

  const tableId = Urls.extractEntityId(params.tableId);
  const measureId = Urls.extractEntityId(params.measureId);

  const {
    data: measure,
    isLoading: isLoadingMeasure,
    error: measureError,
  } = useGetMeasureQuery(measureId ?? skipToken);

  const {
    table,
    isLoading: isLoadingTable,
    error: tableError,
  } = useLoadTableWithMetadata(measure?.table_id, {
    includeForeignTables: true,
  });

  const handleRemove = useCallback(async () => {
    if (measure == null || tableId == null) {
      return;
    }

    const { error } = await updateMeasure({
      id: measure.id,
      archived: true,
      revision_message: t`Removed from Data Studio`,
    });

    if (error) {
      sendToast({ variant: "negative", message: t`Failed to remove measure` });
    } else {
      sendToast({ icon: "check", message: t`Measure removed` });
      navigate(Urls.dataStudioTableMeasures(tableId));
    }
  }, [measure, tableId, updateMeasure, sendToast, navigate]);

  const isLoading = isLoadingMeasure || isLoadingTable;
  const error = measureError ?? tableError;

  const tabUrls: MeasureTabUrls | null = useMemo(() => {
    if (tableId == null || measureId == null) {
      return null;
    }
    const opts = { id: measureId, name: measure?.name };
    return {
      definition: Urls.dataStudioPublishedTableMeasure(tableId, opts),
      revisions: Urls.dataStudioPublishedTableMeasureRevisions(tableId, opts),
      dependencies: Urls.dataStudioPublishedTableMeasureDependencies(
        tableId,
        opts,
      ),
      tests: Urls.dataTestList(
        Urls.dataStudioPublishedTableMeasure(tableId, opts),
      ),
    };
  }, [tableId, measureId, measure?.name]);

  return {
    isLoading,
    error,
    measure: measure ?? null,
    table: table ?? null,
    tabUrls,
    onRemove: handleRemove,
  };
}
