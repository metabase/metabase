import cx from "classnames";
import { useMemo } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import CS from "metabase/css/core/index.css";
import { Flex, Loader, Text } from "metabase/ui";
import type { Dataset, RawSeries } from "metabase-types/api";

import S from "./CustomColumnPreview.module.css";
import { PreviewTable } from "./PreviewTable";
import {
  type CustomColumnPreview as CustomColumnPreviewSpec,
  getCustomColumnPreviewData,
} from "./custom-column-preview";

type CustomColumnPreviewProps = {
  preview: CustomColumnPreviewSpec;
  rawSeries: RawSeries | null;
  result: Dataset | null;
  error: unknown;
};

export function CustomColumnPreview({
  preview,
  rawSeries,
  result,
  error,
}: CustomColumnPreviewProps) {
  const errorPayload = error || result?.error;
  const series = useMemo(() => {
    if (rawSeries === null || result === null || errorPayload) {
      return null;
    }
    const { cols, rows, calculatedStart } = getCustomColumnPreviewData(
      preview,
      result.data.cols,
      result.data.rows,
    );
    const [{ card, data }] = rawSeries;
    const previewSeries: RawSeries = [
      {
        card,
        data: { ...data, cols, rows, results_metadata: { columns: cols } },
      },
    ];
    return { previewSeries, calculatedStart, rowCount: rows.length };
  }, [preview, rawSeries, result, errorPayload]);

  return (
    <Flex
      className={cx(S.root, CS.bordered, CS.shadowed, CS.rounded, CS.bgWhite)}
      direction="column"
      data-testid="custom-column-preview"
    >
      <CustomColumnPreviewContent errorPayload={errorPayload} series={series} />
    </Flex>
  );
}

type CustomColumnPreviewContentProps = {
  errorPayload: unknown;
  series: {
    previewSeries: RawSeries;
    calculatedStart: number;
    rowCount: number;
  } | null;
};

function CustomColumnPreviewContent({
  errorPayload,
  series,
}: CustomColumnPreviewContentProps) {
  if (errorPayload) {
    return (
      <Text c="feedback-negative" fz="sm" px="md" py="sm">
        {getErrorMessage(errorPayload, t`Could not fetch preview`)}
      </Text>
    );
  }
  if (series === null) {
    return (
      <Flex align="center" justify="center" p="xl">
        <Loader size="xl" />
      </Flex>
    );
  }
  if (series.rowCount === 0) {
    return (
      <Text c="text-secondary" fz="sm" px="md" py="sm">
        {t`No rows`}
      </Text>
    );
  }
  return (
    <PreviewTable
      series={series.previewSeries}
      calculatedStart={series.calculatedStart}
    />
  );
}
