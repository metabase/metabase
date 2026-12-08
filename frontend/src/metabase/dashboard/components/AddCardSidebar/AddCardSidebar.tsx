import { useCallback } from "react";
import { t } from "ttag";

import { canUserCreateQueries } from "metabase/current-user";
import { useDashboardContext } from "metabase/dashboard/context";
import { useDispatch, useSelector } from "metabase/redux";
import { ActionIcon, Box, Button, Flex, Icon, Text } from "metabase/ui";
import type { CardId } from "metabase-types/api";

import { addEmptyCard, addMeasureCard } from "../CardQuerySidebar";
import { DraggableQuestionList } from "../QuestionDrag/DraggableQuestionList";
import S from "../QuestionDrag/QuestionDrag.module.css";

export function AddCardSidebar() {
  const { dashboard, selectedTabId, addCardToDashboard, closeSidebar } =
    useDashboardContext();
  const canCreateQueries = useSelector(canUserCreateQueries);
  const dispatch = useDispatch();
  const handleAddCard = useCallback(
    (cardId: CardId) => {
      if (dashboard) {
        addCardToDashboard({
          dashId: dashboard.id,
          cardId,
          tabId: selectedTabId,
        });
      }
    },
    [addCardToDashboard, dashboard, selectedTabId],
  );

  // PROTOTYPE: the card builder side panel. Figma: "Replace the visualizer",
  // nodes 132:7472 (the panel) and 133:8476 (the "New" menu).
  return (
    <Box
      component="aside"
      className={S.addPanel}
      data-testid="add-card-sidebar"
    >
      <Flex className={S.addPanelHeader}>
        <Text fw="bold" lh="1rem">{t`Add`}</Text>
        <Flex align="center" gap="md">
          {canCreateQueries && (
            <Button
              rightSection={<Icon name="add" />}
              // a new card whose query is written here, in the notebook
              onClick={() => dispatch(addEmptyCard({ isNewQuery: true }))}
            >{t`New`}</Button>
          )}
          <ActionIcon
            variant="subtle"
            w="2rem"
            h="2rem"
            c="text-primary"
            aria-label={t`Close`}
            onClick={closeSidebar}
          >
            <Icon name="close" />
          </ActionIcon>
        </Flex>
      </Flex>
      <DraggableQuestionList
        dashboardId={dashboard?.id}
        onAdd={handleAddCard}
        onAddMeasure={(measure) => dispatch(addMeasureCard(measure))}
      />
    </Box>
  );
}
