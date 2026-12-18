import cx from "classnames";
import { useState } from "react";
import { t } from "ttag";

import { useDispatch } from "metabase/redux";
import { ActionIcon, Box, Button, Flex, Icon, Text } from "metabase/ui";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import type { DashboardCard } from "metabase-types/api";

import { openAddQuestionSidebar } from "../../actions/ui";

import { SeriesQueryEditor } from "./SeriesQueryEditor";
import { QueryResult } from "./SqlPanel";
import S from "./SqlPanel.module.css";
import { applyCardDraft, dismissSqlCard } from "./actions";
import type { CardDraft } from "./card-draft";

/**
 * PROTOTYPE: the notebook editor of a card's query, in the card's side panel (Version C), with
 * the top bar, "Expand" and the buttons of the SQL panel. Each change that can run shows on the
 * card at once, so there is nothing to run. "Expand" lets it take the place of the dashboard:
 * the card's result on the left half, the notebook on the right.
 * Figma: "Replace the visualizer", nodes 210:16350 and 221:4132 (expanded).
 */
export function NotebookPanel({
  dashcard,
  draft,
  seriesId,
  onExit,
}: {
  dashcard: DashboardCard;
  draft: CardDraft;
  /** The series whose query is open; `null` for the new query of a card that was made for it */
  seriesId: string | null;
  /** Back to the card's own panel, from the query of one of its series */
  onExit: () => void;
}) {
  const dispatch = useDispatch();
  const isNew = seriesId == null;
  // the card and its series as they were when the panel opened: "Dismiss" goes back to them
  const [original] = useState(dashcard);
  const [originalDraft] = useState(draft);
  const [isExpanded, setIsExpanded] = useState(false);

  const handleDismiss = () => {
    if (isNew) {
      dispatch(dismissSqlCard({ original, removesCard: true }));
      return;
    }
    dispatch(applyCardDraft({ dashcardId: dashcard.id, draft: originalDraft }));
    onExit();
  };

  // Back keeps the work, as "Done" does. A new card that never got a query has nothing to keep:
  // it goes away, so that no empty card is left behind.
  // After a new card is done, the dashboard stays in editing, ready for the next card
  const handleDone = () => {
    if (isNew) {
      dispatch(openAddQuestionSidebar());
    } else {
      onExit();
    }
  };

  const handleBack = () => {
    if (!isNew) {
      onExit();
    } else if (isQuestionDashCard(dashcard)) {
      dispatch(openAddQuestionSidebar());
    } else {
      handleDismiss();
    }
  };

  return (
    <Box
      component="aside"
      className={cx(S.Panel, { [S.isExpanded]: isExpanded })}
      data-testid="card-query-sidebar"
    >
      <Flex className={S.Header}>
        <Flex align="center" gap="xs" miw={0}>
          <ActionIcon
            className={S.HeaderButton}
            variant="subtle"
            aria-label={t`Back`}
            onClick={handleBack}
          >
            <Icon name="arrow_left" />
          </ActionIcon>
          <Text className={S.Title}>
            {isNew ? t`New question` : t`Edit query`}
          </Text>
        </Flex>
        <ActionIcon
          className={S.HeaderButton}
          variant="subtle"
          aria-label={isExpanded ? t`Collapse` : t`Expand`}
          onClick={() => setIsExpanded((value) => !value)}
        >
          <Icon name={isExpanded ? "contract" : "expand"} />
        </ActionIcon>
      </Flex>

      <Box className={S.Main}>
        {isExpanded && (
          <Box className={S.Chart}>
            <QueryResult dashcard={dashcard} />
          </Box>
        )}
        <Box className={S.Steps}>
          <Box className={S.Notebook}>
            <SeriesQueryEditor
              dashcardId={dashcard.id}
              draft={draft}
              seriesIds={isNew ? [] : [seriesId]}
            />
          </Box>
          <Flex className={S.Footer}>
            <Button
              flex={1}
              variant="subtle"
              color="neutral"
              onClick={handleDismiss}
            >{t`Dismiss`}</Button>
            <Button
              flex={1}
              variant="light"
              onClick={handleDone}
            >{t`Done`}</Button>
          </Flex>
        </Box>
      </Box>
    </Box>
  );
}
