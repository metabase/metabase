import type { MouseEvent } from "react";
import { memo, useCallback } from "react";
import { t } from "ttag";

import type { NewParameterOpts } from "metabase/parameters/utils/dashboards";
import { PrototypeIcon, type PrototypeIconName } from "metabase/prototype";
import { Tooltip, UnstyledButton } from "metabase/ui";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { isCartesianChart } from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";
import type {
  DashCardId,
  DashCardSeries,
  DashboardCard,
  VisualizationSettings,
} from "metabase-types/api";

import { BuilderToolbar } from "./BuilderToolbar";
import { BuilderToolbarMoreMenu } from "./BuilderToolbarMoreMenu";
import { BuilderToolbarTimeControls } from "./BuilderToolbarTimeControls";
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
 * PROTOTYPE: while editing, a card has a dark toolbar above it: the dates and the time unit of a
 * chart over time, then "Duplicate", "Delete" and a menu with the rest. The card's other settings
 * are in the card builder's side panel. The props stay those of the panel this replaces.
 * Figma: "Replace the visualizer", nodes 156:25031, 156:25176 and 156:24942.
 */
function DashCardActionsPanelInner({
  series,
  dashcard,
  question,
  isLoading,
  isTrashedOnRemove,
  onDuplicate,
  onRemove,
  showClickBehaviorSidebar,
  onAddParameter,
  onMouseDown,
}: Props) {
  const handleRemoveCard = useCallback(() => {
    if (dashcard) {
      onRemove(dashcard);
    }
  }, [dashcard, onRemove]);

  const display = series[0]?.card.display ?? dashcard?.card.display;
  // A saved metric is stored as a number, and the dashboard draws it as a line over its default
  // time grouping; a number with no time grouping gets no time controls anyway.
  const hasTimeAxis =
    display != null && (isCartesianChart(display) || display === "scalar");

  return (
    <BuilderToolbar onMouseDown={onMouseDown}>
      {dashcard != null && isQuestionDashCard(dashcard) && hasTimeAxis && (
        <BuilderToolbarTimeControls dashcard={dashcard} />
      )}
      {/* The actions are always there; one that can't be used says why */}
      <BuilderToolbarButton
        label={t`Duplicate`}
        icon="copy"
        disabledReason={
          isLoading || dashcard == null
            ? t`Wait for the card to load`
            : undefined
        }
        onClick={onDuplicate}
      />
      <BuilderToolbarButton
        label={isTrashedOnRemove ? t`Remove and trash` : t`Delete`}
        icon="trash"
        onClick={handleRemoveCard}
      />
      {dashcard != null && (
        <BuilderToolbarMoreMenu
          series={series}
          dashcard={dashcard}
          question={question}
          onAddClickBehavior={showClickBehaviorSidebar}
          onAddParameter={onAddParameter}
        />
      )}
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
