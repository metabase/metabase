import { useCallback } from "react";
import { t } from "ttag";

import {
  canUserCreateNativeQueries,
  canUserCreateQueries,
} from "metabase/current-user";
import { useDashboardContext } from "metabase/dashboard/context";
import { PROTOTYPE_VERSION, usePrototypeSetting } from "metabase/prototype";
import { useDispatch, useSelector } from "metabase/redux";
import { Button, Icon } from "metabase/ui";
import type { CardId } from "metabase-types/api";

import {
  addEmptyCard,
  addMeasureCard,
  addQuestionPartToDashboard,
} from "../CardQuerySidebar";

import { AddPanel, NewCardMenu } from "./AddPanel";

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

  // a new card whose query is written here, in the notebook
  const handleNewQuestion = () => dispatch(addEmptyCard({ isNewQuery: true }));
  const handleNewSql = () => dispatch(addEmptyCard({ isNewSql: true }));

  return (
    <AddPanel
      dashboardId={dashboard?.id}
      newButton={
        canCreateQueries &&
        (version === "a" ? (
          <Button
            variant="subtle"
            size="compact-md"
            leftSection={<Icon name="add" />}
            onClick={handleNewQuestion}
          >{t`New`}</Button>
        ) : (
          // Version B and later: a new card from the notebook, or from SQL
          <NewCardMenu
            onNewQuestion={handleNewQuestion}
            onNewSql={canCreateNativeQueries ? handleNewSql : undefined}
          />
        ))
      }
      onAdd={handleAddCard}
      onAddMeasure={(measure) => dispatch(addMeasureCard(measure))}
      onAddPart={(added) => dispatch(addQuestionPartToDashboard(added))}
      onClose={closeSidebar}
    />
  );
}
