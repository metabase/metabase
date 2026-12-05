import { useCallback } from "react";

import { Sidebar } from "metabase/common/components/Sidebar";
import { useDashboardContext } from "metabase/dashboard/context";
import { Box } from "metabase/ui";
import type { CardId } from "metabase-types/api";

import { DraggableQuestionList } from "../QuestionDrag/DraggableQuestionList";
import S from "../QuestionDrag/QuestionDrag.module.css";

export function AddCardSidebar() {
  const { dashboard, selectedTabId, addCardToDashboard, closeSidebar } =
    useDashboardContext();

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
