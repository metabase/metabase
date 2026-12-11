import { useCallback } from "react";
import { t } from "ttag";

import {
  canUserCreateNativeQueries,
  canUserCreateQueries,
} from "metabase/current-user";
import { useDashboardContext } from "metabase/dashboard/context";
import { PROTOTYPE_VERSION, usePrototypeSetting } from "metabase/prototype";
import { useDispatch, useSelector } from "metabase/redux";
import { ActionIcon, Box, Button, Flex, Icon, Menu, Text } from "metabase/ui";
import type { CardId } from "metabase-types/api";

import { addEmptyCard, addMeasureCard } from "../CardQuerySidebar";
import { DraggableQuestionList } from "../QuestionDrag/DraggableQuestionList";
import S from "../QuestionDrag/QuestionDrag.module.css";

export function AddCardSidebar() {
  const { dashboard, selectedTabId, addCardToDashboard, closeSidebar } =
    useDashboardContext();
  const canCreateQueries = useSelector(canUserCreateQueries);
  const canCreateNativeQueries = useSelector(canUserCreateNativeQueries);
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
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
          {canCreateQueries &&
            (version === "a" ? (
              <Button
                variant="subtle"
                size="compact-md"
                leftSection={<Icon name="add" />}
                // a new card whose query is written here, in the notebook
                onClick={() => dispatch(addEmptyCard({ isNewQuery: true }))}
              >{t`New`}</Button>
            ) : (
              // Version B and later: a new card from the notebook, or from SQL
              <Menu position="bottom-end">
                <Menu.Target>
                  <Button
                    variant="subtle"
                    size="compact-md"
                    leftSection={<Icon name="add" />}
                  >
                    {t`New`}
                  </Button>
                </Menu.Target>
                <Menu.Dropdown>
                  <Menu.Item
                    leftSection={<Icon name="notebook" />}
                    onClick={() => dispatch(addEmptyCard({ isNewQuery: true }))}
                  >{t`Question`}</Menu.Item>
                  {canCreateNativeQueries && (
                    <Menu.Item
                      leftSection={<Icon name="sql" />}
                      onClick={() => dispatch(addEmptyCard({ isNewSql: true }))}
                    >{t`SQL query`}</Menu.Item>
                  )}
                </Menu.Dropdown>
              </Menu>
            ))}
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
