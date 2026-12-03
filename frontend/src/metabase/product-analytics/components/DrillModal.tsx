import { useMemo } from "react";
import { noop } from "underscore";

import { skipToken, useGetAdhocQueryQuery } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { useNumberFormatter } from "metabase/common/hooks/use-number-formatter";
import { getRowCountMessage } from "metabase/common/utils/get-row-count-message";
import {
  Alert,
  Box,
  Center,
  Group,
  Icon,
  Loader,
  Modal,
  Text,
} from "metabase/ui";
import Visualization from "metabase/visualizations/components/Visualization";
import * as Lib from "metabase-lib";
import type {
  CardDisplayType,
  RawSeries,
  VisualizationSettings,
} from "metabase-types/api";

import { canWriteNativeQuery } from "../native-question";
import type { DrillBuild } from "../use-analysis";

import { OpenNativeQuestionButton } from "./OpenNativeQuestionButton";

const DISPLAY: CardDisplayType = "table";

type DrillModalProps = {
  /** What the actors have in common. Null when the analysis can't say. */
  title: string | null;
  drill: DrillBuild;
  vizSettings: VisualizationSettings;
  onClose: () => void;
};

/** A table of the actors in a clicked cell of an analysis's chart. */
export const DrillModal = ({
  title,
  drill,
  vizSettings,
  onClose,
}: DrillModalProps) => {
  const { query } = drill;
  const datasetQuery = useMemo(
    () => (query !== undefined ? Lib.toJsQuery(query) : undefined),
    [query],
  );
  // `currentData`, not `data`: `data` keeps the previous query's result.
  const {
    currentData: dataset,
    error: requestError,
    isFetching,
  } = useGetAdhocQueryQuery(datasetQuery ?? skipToken);
  const formatNumber = useNumberFormatter();

  const rawSeries = useMemo(
    (): RawSeries | null =>
      datasetQuery !== undefined &&
      dataset?.data !== undefined &&
      dataset.error === undefined
        ? [
            {
              card: {
                name: title ?? undefined,
                display: DISPLAY,
                visualization_settings: vizSettings,
                dataset_query: datasetQuery,
              },
              data: dataset.data,
            },
          ]
        : null,
    [title, vizSettings, datasetQuery, dataset],
  );
  // A query that fails still answers 202, with its error in the body.
  const error = drill.error ?? requestError ?? dataset?.error;
  const rowCountMessage =
    !isFetching && dataset !== undefined && rawSeries !== null
      ? getRowCountMessage(dataset, formatNumber)
      : undefined;

  return (
    <Modal title={title} size="80rem" opened onClose={onClose}>
      {/* A fixed height, so the modal doesn't grow when the result loads. */}
      <Box h="60vh" pos="relative">
        {isFetching && (
          <Center h="100%">
            <Loader />
          </Center>
        )}
        {!isFetching && rawSeries === null && (
          <Alert color="error" icon={<Icon name="warning" />}>
            {getErrorMessage(error)}
          </Alert>
        )}
        {!isFetching && rawSeries !== null && (
          <Visualization
            rawSeries={rawSeries}
            isQueryBuilder={false}
            onChangeCardAndRun={noop}
          />
        )}
      </Box>
      <Group justify="space-between" mt="lg">
        <Text c="text-secondary">{rowCountMessage}</Text>
        {query !== undefined && canWriteNativeQuery(query) && (
          <OpenNativeQuestionButton
            query={query}
            display={DISPLAY}
            vizSettings={vizSettings}
          />
        )}
      </Group>
    </Modal>
  );
};
