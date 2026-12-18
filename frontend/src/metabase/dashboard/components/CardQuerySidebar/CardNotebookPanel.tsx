import cx from "classnames";
import { type ReactNode, useEffect, useRef, useState } from "react";
import { t } from "ttag";

import { loadMetadataForCard } from "metabase/questions/actions";
import { useDispatch } from "metabase/redux";
import { ActionIcon, Box, Button, Flex, Icon, Select, Text } from "metabase/ui";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import type { DashboardCard } from "metabase-types/api";

import { openAddQuestionSidebar } from "../../actions/ui";

import { CardPanelMenu } from "./CardPanelMenu";
import { SeriesQueryEditor } from "./SeriesQueryEditor";
import { QueryResult } from "./SqlPanel";
import S from "./SqlPanel.module.css";
import { applyCardDraft, dismissSqlCard } from "./actions";
import { isAdhocCard } from "./adhoc-card";
import type { CardDraft } from "./card-draft";
import { useRememberedCardDraft } from "./card-drafts";
import { getNotebookQueries } from "./notebook-queries";
import { isNativeDatasetQuery } from "./summarized-query";

/**
 * PROTOTYPE (Version D): the card's panel in its "advanced mode": the notebook, in place of the
 * series and groupings of the "simple mode". "Edit in Notebook" in the "…" menu switches a card
 * to it, for good. A card whose series come from several tables has several queries, so it also
 * has a select to pick the one to edit.
 */
export function CardNotebookPanel({
  dashcard,
  draft,
  title,
  menu,
  onClose,
  onFinish,
}: {
  dashcard: DashboardCard;
  draft: CardDraft;
  /** In place of the "Card" title */
  title?: ReactNode;
  /** In place of the "…" menu of a dashboard card */
  menu?: ReactNode;
  onClose: () => void;
  /** After "Done" or "Dismiss". Without it, the dashboard's "Add" panel opens */
  onFinish?: () => void;
}) {
  const dispatch = useDispatch();
  const finish = onFinish ?? (() => dispatch(openAddQuestionSidebar()));
  const [isExpanded, setIsExpanded] = useState(false);
  // what "Dismiss" goes back to: the card as it was before the first change made here, if any
  const originalDraftRef = useRef<CardDraft | null>(null);

  // after a reload, the notebook needs the fields of the card's tables before it opens
  const [isLoaded, setIsLoaded] = useState(false);
  const [cards] = useState(() =>
    isQuestionDashCard(dashcard)
      ? [dashcard.card, ...(dashcard.series ?? [])]
      : [],
  );
  useEffect(() => {
    let isCancelled = false;
    Promise.allSettled(
      cards.map((card) =>
        dispatch(
          loadMetadataForCard(
            // the server doesn't know the id of a card that isn't saved yet
            isAdhocCard(card) ? { ...card, id: undefined } : card,
          ),
        ),
      ),
    ).then(() => !isCancelled && setIsLoaded(true));
    return () => {
      isCancelled = true;
    };
  }, [cards, dispatch]);

  // The query that is open, by the series it makes; a new `key` opens the notebook afresh
  const [editor, setEditor] = useState<{ key: number; seriesIds: string[] }>({
    key: 0,
    seriesIds: [],
  });
  const queries = getNotebookQueries(draft, editor.seriesIds);
  const openQuery =
    queries.find(({ seriesIds }) =>
      seriesIds.some((id) => editor.seriesIds.includes(id)),
    ) ?? queries[0];
  const openSeriesIds = openQuery?.seriesIds ?? [];
  const isSql = draft.series.some(
    (series) =>
      series.kind === "linked" &&
      openSeriesIds.includes(series.id) &&
      isNativeDatasetQuery(series.card.dataset_query),
  );

  // A change from outside the notebook, e.g. the card's time unit in its toolbar, opens it afresh
  const rememberedDraft = useRememberedCardDraft(dashcard.id);
  const knownDraftRef = useRef(rememberedDraft);
  useEffect(() => {
    if (rememberedDraft !== knownDraftRef.current) {
      knownDraftRef.current = rememberedDraft;
      setEditor(({ key, seriesIds }) => ({ key: key + 1, seriesIds }));
    }
  }, [rememberedDraft]);

  const handleDismiss = () => {
    const originalDraft = originalDraftRef.current;
    if (originalDraft?.series.length === 0 && onFinish == null) {
      // the card was empty before: there is nothing to go back to
      dispatch(dismissSqlCard({ original: dashcard, removesCard: true }));
      return;
    }
    if (originalDraft != null) {
      dispatch(
        applyCardDraft({ dashcardId: dashcard.id, draft: originalDraft }),
      );
    }
    finish();
  };

  return (
    <Box
      component="aside"
      className={cx(S.Panel, { [S.isExpanded]: isExpanded })}
      data-testid="card-query-sidebar"
    >
      <Flex className={S.Header}>
        {title ?? <Text className={S.Title}>{t`Card`}</Text>}
        <Flex align="center" gap="md">
          {menu ?? <CardPanelMenu dashcard={dashcard} />}
          <ActionIcon
            className={S.HeaderButton}
            variant="subtle"
            aria-label={isExpanded ? t`Collapse` : t`Expand`}
            onClick={() => setIsExpanded((value) => !value)}
          >
            <Icon name={isExpanded ? "contract" : "expand"} />
          </ActionIcon>
          <ActionIcon
            className={S.HeaderButton}
            variant="subtle"
            aria-label={t`Close`}
            onClick={onClose}
          >
            <Icon name="close" />
          </ActionIcon>
        </Flex>
      </Flex>

      <Box className={S.Main}>
        {isExpanded && (
          <Box className={S.Chart}>
            <QueryResult dashcard={dashcard} />
          </Box>
        )}
        <Box className={S.Steps}>
          {queries.length > 1 && openQuery != null && (
            <Select
              className={S.QueryPicker}
              aria-label={t`Query to edit`}
              allowDeselect={false}
              value={openQuery.seriesIds[0]}
              data={queries.map(({ seriesIds, label }) => ({
                value: seriesIds[0],
                label,
              }))}
              onChange={(seriesId) => {
                const picked = getNotebookQueries(draft).find(({ seriesIds }) =>
                  seriesIds.some((id) => id === seriesId),
                );
                if (picked != null) {
                  setEditor(({ key }) => ({
                    key: key + 1,
                    seriesIds: picked.seriesIds,
                  }));
                }
              }}
            />
          )}
          {isSql && (
            <Text c="text-secondary" px="lg" pb="xl">
              {t`This query is written in SQL, so it can't be edited in the notebook.`}
            </Text>
          )}
          {isLoaded && !isSql && (
            <Box className={S.Notebook}>
              <SeriesQueryEditor
                key={editor.key}
                dashcardId={dashcard.id}
                draft={draft}
                seriesIds={openSeriesIds}
                onApply={(nextDraft, seriesIds) => {
                  originalDraftRef.current ??= draft;
                  knownDraftRef.current = nextDraft;
                  setEditor(({ key }) => ({ key, seriesIds }));
                }}
              />
            </Box>
          )}
          <Flex className={S.Footer}>
            <Button
              flex={1}
              variant="subtle"
              color="neutral"
              onClick={handleDismiss}
            >{t`Dismiss`}</Button>
            <Button flex={1} variant="light" onClick={finish}>{t`Done`}</Button>
          </Flex>
        </Box>
      </Box>
    </Box>
  );
}
