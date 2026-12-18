import type { ReactNode } from "react";

import {
  MeasuredSkeleton,
  SkeletonSwap,
} from "metabase/common/components/Skeletons";

import S from "./DashCardCrossfade.module.css";

type DashCardCrossfadeProps = {
  /** Only dashboard cards are revealed whole; elsewhere they show as is. */
  enabled: boolean;
  loading: boolean;
  /** Whether the card's query is taking longer than a query usually does. */
  isSlow: boolean;
  /** The card's title row, if it has one. */
  header: ReactNode;
  /** The chart-shaped skeleton the card shows while its query runs. */
  loadingView: ReactNode;
  /** Whatever the card shows once its query is done. */
  children: ReactNode;
};

/**
 * Reveals a dashboard card as one unit once its query is done and its chart
 * has drawn. Until then its title is a skeleton bar as long as the real
 * title, over the chart-shaped loading view. A card that's slow to load gets
 * its real title back, so its link and menu can be used during the wait.
 */
export function DashCardCrossfade({
  enabled,
  loading,
  isSlow,
  header,
  loadingView,
  children,
}: DashCardCrossfadeProps) {
  if (!enabled) {
    return (
      <>
        {header}
        {children}
      </>
    );
  }

  const isHeaderMeasured = header != null && !isSlow;

  return (
    <SkeletonSwap
      loading={loading}
      className={S.root}
      skeleton={
        <>
          {isHeaderMeasured ? (
            <MeasuredSkeleton className={S.header}>{header}</MeasuredSkeleton>
          ) : (
            header
          )}
          <div className={S.chart}>{loadingView}</div>
        </>
      }
    >
      {header}
      {children}
    </SkeletonSwap>
  );
}
