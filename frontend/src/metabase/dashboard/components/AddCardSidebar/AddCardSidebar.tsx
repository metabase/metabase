import { useCallback } from "react";
import { t } from "ttag";

import { Sidebar } from "metabase/common/components/Sidebar";
import {
  canUserCreateNativeQueries,
  canUserCreateQueries,
} from "metabase/current-user";
import { useDashboardContext } from "metabase/dashboard/context";
import { useDispatch, useSelector } from "metabase/redux";
import { ActionIcon, Box, Button, Flex, Icon, Menu, Text } from "metabase/ui";
import type { CardId } from "metabase-types/api";

import { useIsCardBuilder } from "../DashboardMode";
import { DraggableQuestionList } from "../QuestionDrag/DraggableQuestionList";
import S from "../QuestionDrag/QuestionDrag.module.css";
import { addDashboardQuestion } from "../QuestionPicker/actions";

export function AddCardSidebar() {
  const {
    dashboard,
    selectedTabId,
    addCardToDashboard,
    closeSidebar,
    onNewQuestion,
  } = useDashboardContext();
  const canCreateQueries = useSelector(canUserCreateQueries);
  const canCreateNativeQueries = useSelector(canUserCreateNativeQueries);
  const dispatch = useDispatch();
  const isCardBuilder = useIsCardBuilder();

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

  // PROTOTYPE: the "Card builder" side panel. Figma: "Replace the visualizer",
  // nodes 132:7472 (the panel) and 133:8476 (the "New" menu).
  if (isCardBuilder) {
    return (
      <Box
        component="aside"
        className={S.addPanel}
        data-testid="add-card-sidebar"
      >
        <Flex className={S.addPanelHeader}>
          <Text fw="bold" lh="1rem">{t`Add`}</Text>
          <Flex align="center" gap="md">
            {(canCreateQueries || canCreateNativeQueries) && (
              <Menu position="bottom-end">
                <Menu.Target>
                  <Button rightSection={<Icon name="add" />}>{t`New`}</Button>
                </Menu.Target>
                <Menu.Dropdown miw="16rem">
                  {canCreateQueries && (
                    <Menu.Item
                      leftSection={<Icon name="insight" />}
                      onClick={onNewQuestion}
                    >{t`Question`}</Menu.Item>
                  )}
                  {canCreateNativeQueries && (
                    <Menu.Item
                      leftSection={<Icon name="sql" />}
                      onClick={() => dispatch(addDashboardQuestion("native"))}
                    >{t`Native query`}</Menu.Item>
                  )}
                </Menu.Dropdown>
              </Menu>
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
          onClose={closeSidebar}
          isFlat
        />
      </Box>
    );
  }

  return (
    <Sidebar data-testid="add-card-sidebar">
      <Box className={S.sidebar}>
        <DraggableQuestionList
          dashboardId={dashboard?.id}
          onAdd={handleAddCard}
          onClose={closeSidebar}
        />
      </Box>
    </Sidebar>
  );
}
