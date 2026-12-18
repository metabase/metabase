import { useCallback, useEffect, useMemo } from "react";

import {
  canUserCreateNativeQueries,
  canUserCreateQueries,
} from "metabase/current-user";
import { getSketchTabCards } from "metabase/dashboard/dashboard-sketch";
import { useDashboardSketch } from "metabase/dashboard/hooks/use-dashboard-sketch";
import { getDashboardSketchTabId } from "metabase/dashboard/selectors";
import { useSelector } from "metabase/redux";
import type { DashboardCard } from "metabase-types/api";

import { useDashboardContext } from "../../../context";
import {
  DashboardGridConnected,
  type DashboardGridProps,
} from "../../DashboardGrid";
import { DashboardGridSkeleton } from "../../DashboardGridSkeleton";
import {
  DashboardEmptyState,
  DashboardEmptyStateWithoutAddPrompt,
} from "../DashboardEmptyState/DashboardEmptyState";

export const Grid = ({
  className,
  style,
  p,
}: Pick<DashboardGridProps, "className" | "style" | "p">) => {
  const {
    dashboard,
    dashboardId,
    selectedTabId,
    isEditing,
    onRefreshPeriodChange,
    isLoadingWithoutCards,
    onAddQuestion,
    isEditableDashboard,
  } = useDashboardContext();

  const currentTabDashcards = useMemo(() => {
    if (!dashboard || !Array.isArray(dashboard.dashcards)) {
      return [];
    }
    if (!selectedTabId) {
      return dashboard.dashcards;
    }
    return dashboard.dashcards.filter(
      (dc: DashboardCard) => dc.dashboard_tab_id === selectedTabId,
    );
  }, [dashboard, selectedTabId]);
  const tabHasCards = currentTabDashcards.length > 0;
  const dashboardHasCards = dashboard && dashboard.dashcards.length > 0;

  /**
   * In the original code before (metabase#59529), we render `DashboardEmptyStateWithoutAddPrompt` directly
   * inside `PublicOrEmbeddedDashboardView` and this component doesn't need to check conditions that relies
   * on `GET /api/database`. After the consolidation every dashboard uses the same component, so we probably
   * missed this case.
   */
  const hasDataAccess = useSelector(canUserCreateQueries);
  const hasNativeWrite = useSelector(canUserCreateNativeQueries);
  const canCreateQuestions = hasDataAccess || hasNativeWrite;

  const handleSetEditing = useCallback(() => {
    if (!isEditing) {
      onRefreshPeriodChange(null);
    }
  }, [isEditing, onRefreshPeriodChange]);

  const handleAddQuestion = useCallback(() => {
    handleSetEditing();
    onAddQuestion?.(dashboard);
  }, [handleSetEditing, dashboard, onAddQuestion]);

  const isEmpty = !dashboardHasCards || (dashboardHasCards && !tabHasCards);

  // A refetch of a dashboard that's already open keeps its cards on screen,
  // but shouldn't flash the empty state while it might be gaining cards.
  const isRefetchingWhileEmpty = isLoadingWithoutCards && isEmpty;
  const isLoading = !dashboard || isRefetchingWhileEmpty;

  const { sketch, rememberSketch } = useDashboardSketch(dashboardId);
  const sketchTabId = useSelector((state) =>
    sketch && dashboardId != null
      ? getDashboardSketchTabId(state, dashboardId, sketch)
      : null,
  );
  const sketchCards = useMemo(
    () => (sketch ? getSketchTabCards(sketch, sketchTabId) : []),
    [sketch, sketchTabId],
  );

  useEffect(() => {
    if (!isLoading && !isEditing) {
      rememberSketch();
    }
  }, [isLoading, isEditing, rememberSketch]);

  // Swapped for the real grid at once, rather than revealed: the cards land
  // where their skeletons were, and each reveals itself when its query is done
  const gridSkeleton = (
    <DashboardGridSkeleton
      cards={sketchCards}
      isFixedWidth={sketch?.isFixedWidth ?? true}
    />
  );

  if (isLoading) {
    return gridSkeleton;
  }

  if (isEmpty) {
    if (!dashboardHasCards) {
      return isEditableDashboard ? (
        <DashboardEmptyState
          canCreateQuestions={canCreateQuestions}
          addQuestion={handleAddQuestion}
          isDashboardEmpty={true}
          isEditing={isEditing}
        />
      ) : (
        <DashboardEmptyStateWithoutAddPrompt isDashboardEmpty={true} />
      );
    }

    return isEditableDashboard ? (
      <DashboardEmptyState
        canCreateQuestions={canCreateQuestions}
        addQuestion={handleAddQuestion}
        isDashboardEmpty={false}
        isEditing={isEditing}
      />
    ) : (
      <DashboardEmptyStateWithoutAddPrompt isDashboardEmpty={false} />
    );
  }

  return (
    <DashboardGridConnected
      handleSetEditing={handleSetEditing}
      className={className}
      style={style}
      p={p}
      sizingPlaceholder={gridSkeleton}
    />
  );
};
