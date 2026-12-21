import { useClipboard, useDisclosure } from "@mantine/hooks";
import cx from "classnames";
import { useEffect, useMemo, useState } from "react";
import { P, match } from "ts-pattern";
import { t } from "ttag";
import { noop } from "underscore";

import { skipToken, useGetAdhocQueryQuery } from "metabase/api";
import type { GeneratedCard } from "metabase/api/ai-streaming/schemas";
import type { MetabotChartRun } from "metabase/api/dataset";
import { ForwardRefLink } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { SaveQuestionModal } from "metabase/common/components/SaveQuestionModal";
import { serializeChartClipboard } from "metabase/common/utils/chart-clipboard";
import { markChartSaved } from "metabase/metabot/state";
import { useQuestionFromOptsBuilder } from "metabase/metadata-store";
import { useDispatch } from "metabase/redux";
import { addUndo } from "metabase/redux/undo";
import { useNavigate } from "metabase/router";
import { useSetting } from "metabase/settings";
import {
  ActionIcon,
  Anchor,
  Box,
  Button,
  Center,
  Flex,
  Icon,
  Tooltip,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import Visualization from "metabase/visualizations/components/Visualization";
import { ErrorView } from "metabase/visualizations/components/Visualization/ErrorView";
import { getDatasetError, getGenericErrorMessage } from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";
import type { DashboardTabId } from "metabase-types/api";

import { useSaveMetabotEntityMutation } from "../../api";
import { useSavedChartCardId } from "../../hooks";

import S from "./MetabotInlineChart.module.css";

/**
 * The charts whose query ran since the page loaded. A chart that mounts again,
 * as after the Metabot sidebar closes and opens, runs its query again; that
 * run is a rerun.
 */
const CHART_RUN_KEYS = new Set<string>();

/**
 * Renders a Metabot-generated `card` entity as a live, read-only chart inline in
 * the conversation: it runs the card's embedded query ad-hoc and renders the
 * result, in readonly mode only once Run query is clicked; the title bar links
 * out to the full question.
 */
export function MetabotInlineChart({
  value,
  readonly = false,
  conversationId,
  messageId,
  isRerun = false,
  size,
}: {
  value: GeneratedCard;
  readonly?: boolean;
  conversationId: string;
  /** The external id of the assistant message that holds the chart. */
  messageId?: string;
  /** Whether the chart is drawn again, not for the reply that made it. */
  isRerun?: boolean;
  size: "md" | "lg";
}) {
  const { id: chartId, title, description, display, query } = value;
  const datasetQuery = query.query;
  // Charts of older messages have no settings.
  const visualizationSettings = useMemo(
    () => value.visualization_settings ?? {},
    [value.visualization_settings],
  );
  const clipboard = useClipboard();
  const savedCardId = useSavedChartCardId(chartId);
  const siteUrl = useSetting("site-url");

  const buildQuestion = useQuestionFromOptsBuilder();
  const question = useMemo(() => {
    const base = buildQuestion({
      dataset_query: datasetQuery,
      visualization_settings: visualizationSettings,
      name: title,
      display: display ?? undefined,
    }).setDescription(description ?? null);
    return display != null ? base.lockDisplay() : base.setDefaultDisplay();
  }, [
    buildQuestion,
    datasetQuery,
    visualizationSettings,
    title,
    description,
    display,
  ]);

  const card = useMemo(() => question.card(), [question]);

  const clipboardPayload = useMemo(
    () =>
      serializeChartClipboard(
        {
          name: title,
          description,
          display: question.display(),
          dataset_query: datasetQuery,
          visualization_settings: visualizationSettings,
        },
        siteUrl,
      ),
    [
      title,
      description,
      question,
      datasetQuery,
      visualizationSettings,
      siteUrl,
    ],
  );

  const link = useMemo(
    () =>
      savedCardId != null
        ? Urls.question(question.setId(savedCardId))
        : Urls.generatedCard(value),
    [question, savedCardId, value],
  );

  const [isRunRequested, { open: requestRun }] = useDisclosure(false);
  const shouldRunQuery = !readonly || isRunRequested;
  const chartRunKey = `${conversationId}:${messageId ?? ""}:${chartId}`;
  // Fixed at mount: a later change of the message's state must not start
  // another run of the query.
  const [metabotRun] = useState<MetabotChartRun>(() => ({
    conversation_id: conversationId,
    message_id: messageId,
    rerun: isRerun || CHART_RUN_KEYS.has(chartRunKey),
  }));
  useEffect(() => {
    if (shouldRunQuery) {
      CHART_RUN_KEYS.add(chartRunKey);
    }
  }, [shouldRunQuery, chartRunKey]);
  const { data: dataset, error } = useGetAdhocQueryQuery(
    shouldRunQuery ? { ...datasetQuery, metabot_run: metabotRun } : skipToken,
  );

  const rawSeries = useMemo(
    () => (dataset ? [{ card, data: dataset.data }] : null),
    [card, dataset],
  );

  const datasetError = dataset ? getDatasetError(dataset) : undefined;
  const requestError = error
    ? { message: getGenericErrorMessage(), icon: "warning" as const }
    : undefined;
  const chartError = datasetError ?? requestError;

  return (
    <Box
      className={cx(S.container, size === "lg" && S.large)}
      data-testid="metabot-inline-chart"
    >
      <Flex className={S.header} align="center" gap="sm">
        <Anchor
          className={S.title}
          component={ForwardRefLink}
          to={link}
          target="_blank"
          fw="bold"
          size="md"
          lh="1rem"
          flex={1}
          miw={0}
          truncate
        >
          {title}
        </Anchor>
        <Tooltip label={clipboard.copied ? t`Copied` : t`Copy chart`}>
          <ActionIcon
            variant="subtle"
            aria-label={t`Copy chart`}
            onClick={() => clipboard.copy(clipboardPayload)}
          >
            <Icon name="copy" size={16} />
          </ActionIcon>
        </Tooltip>
        <SaveChartAction
          conversationId={conversationId}
          chartId={chartId}
          savedCardId={savedCardId}
          question={question}
          readonly={readonly}
        />
      </Flex>
      <Box className={S.viz}>
        {!shouldRunQuery ? (
          <Center h="100%" p="lg">
            <Button
              variant="filled"
              leftSection={<Icon name="play_outlined" aria-hidden />}
              onClick={requestRun}
            >
              {t`Run query`}
            </Button>
          </Center>
        ) : chartError ? (
          <Center h="100%" p="lg">
            <ErrorView error={chartError.message} icon={chartError.icon} />
          </Center>
        ) : !rawSeries ? (
          <LoadingAndErrorWrapper loading />
        ) : (
          <Visualization
            rawSeries={rawSeries}
            isQueryBuilder={false}
            onChangeCardAndRun={noop}
          />
        )}
      </Box>
    </Box>
  );
}

function SaveChartAction({
  conversationId,
  chartId,
  savedCardId,
  question,
  readonly,
}: {
  conversationId: string;
  chartId: string;
  savedCardId: number | undefined;
  question: Question;
  readonly: boolean;
}) {
  const dispatch = useDispatch();
  const navigate = useNavigate();
  const [saveMetabotEntity] = useSaveMetabotEntityMutation();
  const [isSaveModalOpen, setIsSaveModalOpen] = useState(false);

  const handleCreate = async (
    newQuestion: Question,
    options?: { dashboardTabId?: DashboardTabId },
  ) => {
    const created = await saveMetabotEntity({
      conversation_id: conversationId,
      chart_id: chartId,
      card: {
        ...newQuestion.card(),
        dashboard_tab_id: options?.dashboardTabId,
      },
    }).unwrap();
    const savedQuestion = newQuestion.setId(created.id);
    dispatch(markChartSaved({ entityId: chartId, cardId: created.id }));
    dispatch(
      addUndo({
        icon: "check_filled",
        message: t`Saved`,
        extraAction: {
          label: t`View`,
          action: () => navigate(Urls.question(savedQuestion)),
        },
      }),
    );
    return savedQuestion;
  };

  return (
    <>
      {match({ savedCardId, readonly })
        .with({ savedCardId: P.number }, ({ savedCardId }) => (
          <Button
            component={ForwardRefLink}
            to={Urls.question(question.setId(savedCardId))}
            target="_blank"
            variant="transparent"
            size="compact-md"
            leftSection={<Icon name="check" size={14} />}
          >
            {t`Saved`}
          </Button>
        ))
        .with({ readonly: true }, () => null)
        .with({ savedCardId: P.nullish, readonly: false }, () => (
          <Button
            variant="transparent"
            size="compact-md"
            onClick={() => setIsSaveModalOpen(true)}
          >
            {t`Save`}
          </Button>
        ))
        .exhaustive()}
      {isSaveModalOpen && (
        <SaveQuestionModal
          opened
          question={question}
          originalQuestion={null}
          onCreate={handleCreate}
          onSave={async () => undefined}
          onClose={() => setIsSaveModalOpen(false)}
          closeOnSuccess
        />
      )}
    </>
  );
}
