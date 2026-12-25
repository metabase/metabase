import type { ReactNode } from "react";
import { t } from "ttag";

import { supportsInlineParameters } from "metabase/dashboard/utils";
import { useQuestionFromCard } from "metabase/metadata-store";
import { useDispatch } from "metabase/redux";
import { ActionIcon, Icon, Menu } from "metabase/ui";
import { isQuestionCard, isQuestionDashCard } from "metabase/utils/dashboard";
import { visualizations } from "metabase/viz-core";
import type { DashboardCard } from "metabase-types/api";

import {
  addParameter,
  duplicateCard,
  removeCardFromDashboard,
} from "../../actions";
import { showClickBehaviorSidebar } from "../../actions/ui";
import {
  AddFilterSubMenu,
  MoveToTabSubMenu,
} from "../DashCard/DashCardActionsPanel/BuilderToolbarMoreMenu";
import { canEditQuestion } from "../DashCard/DashCardMenu/utils";

import S from "./CardQuerySidebar.module.css";

/**
 * PROTOTYPE: the "…" menu in the top bar of the card's panel, with the card's actions:
 * "Duplicate", "Add click behavior", "Add a filter", "Move to tab" and "Delete". They follow the rules of the
 * same actions in the toolbar that a card shows on hover. "Edit in Notebook" comes first, while
 * the card is in "simple mode".
 */
export function CardPanelMenu({
  dashcard,
  onEditInNotebook,
}: {
  dashcard: DashboardCard;
  /** Without it the menu has no "Edit in Notebook" */
  onEditInNotebook?: () => void;
}) {
  const dispatch = useDispatch();
  const question = useQuestionFromCard(
    isQuestionCard(dashcard.card) ? dashcard.card : undefined,
  );
  const isQuestion = isQuestionDashCard(dashcard);
  const canAddClickBehavior =
    isQuestion &&
    visualizations.get(dashcard.card.display)?.disableClickBehavior !== true;
  const canAddFilter =
    isQuestion &&
    supportsInlineParameters(dashcard) &&
    question != null &&
    canEditQuestion(question);

  return (
    <CardActionsMenu
      hasQuery={isQuestion}
      onEditInNotebook={onEditInNotebook}
      onDuplicate={() => dispatch(duplicateCard({ id: dashcard.id }))}
      onDelete={() =>
        dispatch(
          removeCardFromDashboard({
            dashcardId: dashcard.id,
            cardId: dashcard.card_id,
          }),
        )
      }
    >
      {canAddClickBehavior && (
        <Menu.Item
          leftSection={<Icon name="click" />}
          onClick={() => dispatch(showClickBehaviorSidebar(dashcard.id))}
        >{t`Add click behavior`}</Menu.Item>
      )}
      {canAddFilter && (
        <AddFilterSubMenu
          onAdd={(options) =>
            dispatch(addParameter({ options, dashcardId: dashcard.id }))
          }
        />
      )}
      <MoveToTabSubMenu dashcardId={dashcard.id} />
    </CardActionsMenu>
  );
}

/** The "…" menu itself, of a dashboard card or of a chart in a document. */
export function CardActionsMenu({
  hasQuery,
  canEditInNotebook = hasQuery,
  onEditInNotebook,
  onDuplicate,
  onDelete,
  children,
}: {
  /** A card with nothing on it yet has no query to edit and nothing to copy */
  hasQuery: boolean;
  canEditInNotebook?: boolean;
  /** Without it the menu has no "Edit in Notebook" */
  onEditInNotebook?: () => void;
  onDuplicate: () => void;
  onDelete: () => void;
  /** More actions, after "Duplicate" */
  children?: ReactNode;
}) {
  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <ActionIcon
          className={S.HeaderButton}
          variant="subtle"
          aria-label={t`Card actions`}
        >
          <Icon name="ellipsis" />
        </ActionIcon>
      </Menu.Target>
      <Menu.Dropdown miw="13rem" data-testid="card-panel-menu">
        {onEditInNotebook != null && (
          <Menu.Item
            leftSection={<Icon name="notebook" />}
            disabled={!canEditInNotebook}
            onClick={onEditInNotebook}
          >{t`Edit in Notebook`}</Menu.Item>
        )}
        <Menu.Item
          leftSection={<Icon name="copy" />}
          disabled={!hasQuery}
          onClick={onDuplicate}
        >{t`Duplicate`}</Menu.Item>
        {children}
        <Menu.Divider />
        <Menu.Item
          leftSection={<Icon name="trash" />}
          onClick={onDelete}
        >{t`Delete`}</Menu.Item>
      </Menu.Dropdown>
    </Menu>
  );
}
