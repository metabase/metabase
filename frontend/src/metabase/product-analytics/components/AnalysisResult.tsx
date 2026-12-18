import { useState } from "react";
import { t } from "ttag";
import { noop } from "underscore";

import { Warnings } from "metabase/common/components/Warnings";
import {
  ActionIcon,
  Alert,
  Box,
  Button,
  Flex,
  Group,
  Icon,
  Stack,
  Text,
  Title,
  Tooltip,
} from "metabase/ui";
import Visualization from "metabase/visualizations/components/Visualization";
import { VisualizationRunningState } from "metabase/visualizations/components/Visualization/VisualizationRunningState";
import { getChartSkeletonImage } from "metabase/visualizations/components/skeletons/ChartSkeleton/ChartSkeleton";
import type { ClickActionsMode } from "metabase/visualizations/types";
import type { RawSeries, VisualizationDisplay } from "metabase-types/api";

import S from "./AnalysisResult.module.css";

type AnalysisResultProps = {
  title: string | undefined;
  display: VisualizationDisplay | undefined;
  /** The result to show. While the analysis reruns, the last run's. */
  rawSeries: RawSeries | null;
  isRunning: boolean;
  error: string | undefined;
  /**
   * What the user has to set up before there's a result to show. It takes the
   * place of the result and of any error.
   */
  incompleteMessage?: string | null;
  isSetupOpen?: boolean;
  /** Opens the setup panel, from a button shown while there's setup to do. */
  onOpenSetup?: () => void;
  mode?: ClickActionsMode;
  isDisplayOpen: boolean;
  /** Shows a button that opens and closes the display panel. */
  onToggleDisplay?: () => void;
};

export const AnalysisResult = ({
  title,
  display,
  rawSeries,
  isRunning,
  error,
  incompleteMessage = null,
  isSetupOpen = false,
  onOpenSetup,
  mode,
  isDisplayOpen,
  onToggleDisplay,
}: AnalysisResultProps) => {
  const [warnings, setWarnings] = useState<string[]>([]);
  const hasHeader = title !== undefined || onToggleDisplay !== undefined;
  const displayLabel = isDisplayOpen
    ? t`Hide display options`
    : t`Show display options`;

  return (
    <Stack flex={1} mih={0}>
      {hasHeader && (
        <Group align="flex-start" wrap="nowrap">
          {title !== undefined && <Title order={4}>{title}</Title>}
          {onToggleDisplay !== undefined && (
            <Tooltip label={displayLabel}>
              <ActionIcon
                ml="auto"
                aria-label={displayLabel}
                aria-pressed={isDisplayOpen}
                // The panel's options come from the chart's result. Once it's
                // open it can always be closed.
                disabled={rawSeries === null && !isDisplayOpen}
                onClick={onToggleDisplay}
              >
                <Icon name="palette" />
              </ActionIcon>
            </Tooltip>
          )}
        </Group>
      )}
      {incompleteMessage !== null ? (
        <IncompleteSetup
          message={incompleteMessage}
          onOpenSetup={!isSetupOpen ? onOpenSetup : undefined}
        />
      ) : (
        <>
          {error !== undefined && (
            <Alert color="error" icon={<Icon name="warning" />}>
              {error}
            </Alert>
          )}
          {/* A run with no last result to keep up shows a skeleton. */}
          {isRunning && rawSeries === null && (
            <Flex
              direction="column"
              flex={1}
              mih={0}
              data-testid="analysis-result-skeleton"
            >
              {getChartSkeletonImage(display)}
            </Flex>
          )}
          {rawSeries !== null && (
            <Box flex={1} mih={0} pos="relative">
              <Warnings warnings={warnings} className={S.warnings} size={18} />
              <Visualization
                rawSeries={rawSeries}
                isQueryBuilder={false}
                mode={mode}
                onChangeCardAndRun={noop}
                onUpdateWarnings={setWarnings}
              />
              {isRunning && <VisualizationRunningState className={S.overlay} />}
            </Box>
          )}
        </>
      )}
    </Stack>
  );
};

type IncompleteSetupProps = {
  message: string;
  onOpenSetup?: () => void;
};

const IncompleteSetup = ({ message, onOpenSetup }: IncompleteSetupProps) => (
  <Stack align="center" justify="center" flex={1} gap="md" ta="center">
    <Title order={4}>{t`Finish setting up this analysis`}</Title>
    <Text c="text-secondary">{message}</Text>
    {onOpenSetup !== undefined && (
      <Button variant="filled" onClick={onOpenSetup}>
        {t`Setup`}
      </Button>
    )}
  </Stack>
);
