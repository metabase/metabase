import type { MouseEvent } from "react";
import { memo, useCallback } from "react";
import { t } from "ttag";

import type { NewParameterOpts } from "metabase/parameters/utils/dashboards";
import { PrototypeIcon, type PrototypeIconName } from "metabase/prototype";
import { Tooltip, UnstyledButton } from "metabase/ui";
import { isVirtualDashCard } from "metabase/utils/dashboard";
import type Question from "metabase-lib/v1/Question";
import type {
  DashCardId,
  DashCardSeries,
  DashboardCard,
  VisualizationSettings,
} from "metabase-types/api";

import { BuilderToolbar } from "./BuilderToolbar";
import S from "./DashCardActionsPanel.module.css";

interface Props {
  series: DashCardSeries;
  dashcard?: DashboardCard;
  question: Question | null;
  isLoading: boolean;
  isPreviewing: boolean;
  hasError: boolean;
  isTrashedOnRemove: boolean;
  onDuplicate: () => void;
  onRemove: (dashcard: DashboardCard) => void;
  onReplaceCard: (dashcard: DashboardCard) => void;
  onReplaceAllDashCardVisualizationSettings: (
    dashcardId: DashCardId,
    settings: VisualizationSettings,
  ) => void;
  onUpdateVisualizationSettings: (
    dashcardId: DashCardId,
    settings: Partial<VisualizationSettings>,
  ) => void;
  showClickBehaviorSidebar: () => void;
  onPreviewToggle: () => void;
  onLeftEdge: boolean;
  onMouseDown: (event: MouseEvent) => void;
  className?: string;
  onAddParameter: (options: NewParameterOpts) => void;
  onEditVisualization?: () => void;
}

/**
 * PROTOTYPE: while editing, a card has a dark toolbar above it with only these
 * three actions. The card's other settings are in the card builder's side
 * panel. The props stay those of the panel this replaces.
 */
function DashCardActionsPanelInner({
  dashcard,
  isLoading,
  isTrashedOnRemove,
  onDuplicate,
  onRemove,
  onReplaceCard,
  onMouseDown,
}: Props) {
  const handleReplaceCard = useCallback(() => {
    if (dashcard) {
      onReplaceCard(dashcard);
    }
  }, [dashcard, onReplaceCard]);

  const handleRemoveCard = useCallback(() => {
    if (dashcard) {
      onRemove(dashcard);
    }
  }, [dashcard, onRemove]);

  // The actions are always there; one that can't be used says why
  const loadingReason = t`Wait for the card to load`;
  return (
    <BuilderToolbar onMouseDown={onMouseDown}>
      <BuilderToolbarButton
        label={t`Duplicate`}
        icon="copy"
        disabledReason={
          isLoading || dashcard == null ? loadingReason : undefined
        }
        onClick={onDuplicate}
      />
      <BuilderToolbarButton
        label={t`Replace`}
        icon="replace"
        disabledReason={
          isLoading || dashcard == null
            ? loadingReason
            : isVirtualDashCard(dashcard)
              ? t`Only a card with a chart can be replaced`
              : undefined
        }
        onClick={handleReplaceCard}
      />
      <BuilderToolbarButton
        label={isTrashedOnRemove ? t`Remove and trash` : t`Delete`}
        icon="trash"
        onClick={handleRemoveCard}
      />
    </BuilderToolbar>
  );
}

interface BuilderToolbarButtonProps {
  label: string;
  icon: PrototypeIconName;
  /** Why the action can't be used now; the button is then disabled */
  disabledReason?: string;
  onClick: () => void;
}

function BuilderToolbarButton({
  label,
  icon,
  disabledReason,
  onClick,
}: BuilderToolbarButtonProps) {
  return (
    <Tooltip label={disabledReason ? `${label}: ${disabledReason}` : label}>
      <UnstyledButton
        className={S.BuilderToolbarButton}
        aria-label={label}
        aria-disabled={disabledReason != null}
        data-disabled={disabledReason != null || undefined}
        onClick={disabledReason == null ? onClick : undefined}
      >
        <PrototypeIcon name={icon} className={S.BuilderToolbarIcon} />
      </UnstyledButton>
    </Tooltip>
  );
}

export const DashCardActionsPanel = memo(DashCardActionsPanelInner);
