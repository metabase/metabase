import { useCallback, useMemo } from "react";
import { t } from "ttag";

import {
  skipToken,
  useGetSegmentQuery,
  useUpdateSegmentMutation,
} from "metabase/api";
import { useLoadTableWithMetadata } from "metabase/common/data-studio/hooks/use-load-table-with-metadata";
import { useToast } from "metabase/common/hooks/use-toast";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";

import type { SegmentTabUrls } from "../../types";

type PublishedTableSegmentPageParams = {
  tableId: string;
  segmentId: string;
};

export function usePublishedTableSegmentPage(
  params: Partial<PublishedTableSegmentPageParams>,
) {
  const navigate = useNavigate();
  const [sendToast] = useToast();
  const [updateSegment] = useUpdateSegmentMutation();

  const tableId = Urls.extractEntityId(params.tableId);
  const segmentId = Urls.extractEntityId(params.segmentId);

  const {
    data: segment,
    isLoading: isLoadingSegment,
    error: segmentError,
  } = useGetSegmentQuery(segmentId ?? skipToken);

  const {
    table,
    isLoading: isLoadingTable,
    error: tableError,
  } = useLoadTableWithMetadata(segment?.table_id, {
    includeForeignTables: true,
  });

  const handleRemove = useCallback(async () => {
    if (segment == null || tableId == null) {
      return;
    }

    const { error } = await updateSegment({
      id: segment.id,
      archived: true,
      revision_message: t`Removed from Data Studio`,
    });

    if (error) {
      sendToast({ variant: "negative", message: t`Failed to remove segment` });
    } else {
      sendToast({ icon: "check", message: t`Segment removed` });
      navigate(Urls.dataStudioTableSegments(tableId));
    }
  }, [segment, tableId, updateSegment, sendToast, navigate]);

  const isLoading = isLoadingSegment || isLoadingTable;
  const error = segmentError ?? tableError;

  const tabUrls: SegmentTabUrls | null = useMemo(() => {
    if (tableId == null || segmentId == null) {
      return null;
    }
    const opts = { id: segmentId, name: segment?.name };
    return {
      definition: Urls.dataStudioPublishedTableSegment(tableId, opts),
      revisions: Urls.dataStudioPublishedTableSegmentRevisions(tableId, opts),
      dependencies: Urls.dataStudioPublishedTableSegmentDependencies(
        tableId,
        opts,
      ),
      tests: Urls.dataStudioPublishedTableSegmentTestList(tableId, opts),
    };
  }, [tableId, segmentId, segment?.name]);

  return {
    isLoading,
    error,
    segment: segment ?? null,
    table: table ?? null,
    tabUrls,
    onRemove: handleRemove,
  };
}
