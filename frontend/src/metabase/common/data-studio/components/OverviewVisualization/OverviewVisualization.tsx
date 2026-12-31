import { useMemo } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { DebouncedFrame } from "metabase/common/components/DebouncedFrame";
import { useQuestionFromCard } from "metabase/metadata-store";
import { QueryVisualization } from "metabase/querying/components/QueryVisualization";
import { Icon, Stack, Text, Title } from "metabase/ui";
import type { Card, Dataset } from "metabase-types/api";

import { useCardQueryData } from "../../hooks/use-card-query-data";

import S from "./OverviewVisualization.module.css";

type MetricCardVisualizationProps = {
  card: Card;
  data: Dataset | undefined;
  error?: unknown;
  isLoading: boolean;
  className?: string;
};

export function MetricCardVisualization({
  card,
  data,
  error,
  isLoading,
  className,
}: MetricCardVisualizationProps) {
  const question = useQuestionFromCard(card);

  const rawSeries = useMemo(
    () => (data ? [{ card, data: data.data }] : null),
    [card, data],
  );

  const hasRequestError =
    !isLoading && data?.error === undefined && error != null;

  return (
    <DebouncedFrame className={S.root}>
      {hasRequestError ? (
        <Stack
          role="alert"
          className={className ?? S.visualization}
          h="100%"
          justify="center"
          align="center"
          gap={0}
          p="lg"
        >
          <Icon name="warning" size={32} c="text-secondary" mb="lg" />
          <Title order={2} c="text-secondary" ta="center">
            {t`There was a problem with this query`}
          </Title>
          <Text c="text-secondary" ta="center" lh="1.25rem" mt="xxs">
            {getErrorMessage(
              error,
              t`An error occurred while running this query.`,
            )}
          </Text>
        </Stack>
      ) : (
        <QueryVisualization
          className={className ?? S.visualization}
          question={question}
          result={data}
          rawSeries={rawSeries}
          queryBuilderMode="dataset"
          isRunnable={false}
          isRunning={isLoading}
          isDirty
          isResultDirty={false}
        />
      )}
    </DebouncedFrame>
  );
}

type OverviewVisualizationProps = {
  card: Card;
};

export function OverviewVisualization({ card }: OverviewVisualizationProps) {
  const { data, error, isLoading } = useCardQueryData(card);

  return (
    <MetricCardVisualization
      card={card}
      data={data}
      error={error}
      isLoading={isLoading}
    />
  );
}
