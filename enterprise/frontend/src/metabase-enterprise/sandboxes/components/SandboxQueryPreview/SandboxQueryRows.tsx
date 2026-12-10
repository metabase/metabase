import { useMemo } from "react";
import { t } from "ttag";
import { noop } from "underscore";

import { useGetAdhocQueryQuery } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Box, Center, Stack, Text } from "metabase/ui";
import Visualization from "metabase/visualizations/components/Visualization";
import { ErrorView } from "metabase/visualizations/components/Visualization/ErrorView";
import { getDatasetError, getGenericErrorMessage } from "metabase/viz-core";
import type { DatasetQuery } from "metabase-types/api";

import { getSandboxQueryCard } from "../../utils";

import S from "./SandboxQueryPreview.module.css";

type SandboxQueryRowsProps = {
  query: DatasetQuery;
};

/** Runs `query` as it is staged, and again whenever it changes, and shows the rows it returns. */
export function SandboxQueryRows({ query }: SandboxQueryRowsProps) {
  const {
    data: dataset,
    error,
    isFetching,
  } = useGetAdhocQueryQuery(query, { refetchOnMountOrArgChange: true });
  const rawSeries = useMemo(
    () =>
      dataset != null
        ? [{ card: getSandboxQueryCard(query), data: dataset.data }]
        : null,
    [dataset, query],
  );
  const errorMessage =
    (dataset != null ? getDatasetError(dataset)?.message : undefined) ??
    (error != null ? getGenericErrorMessage() : undefined);

  return (
    <Stack gap="xs">
      <Text fw="bold">{t`Preview`}</Text>
      <Text size="sm" c="text-secondary">
        {t`The rows this query returns now, before any attribute filter.`}
      </Text>
      <Box className={S.rows} data-testid="sandbox-query-rows">
        {isFetching ? (
          <LoadingAndErrorWrapper loading />
        ) : errorMessage != null || rawSeries == null ? (
          <Center h="100%" p="lg">
            <ErrorView
              error={errorMessage ?? getGenericErrorMessage()}
              icon="warning"
            />
          </Center>
        ) : (
          <Visualization
            rawSeries={rawSeries}
            isQueryBuilder={false}
            onChangeCardAndRun={noop}
          />
        )}
      </Box>
    </Stack>
  );
}
