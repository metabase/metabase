import type { ReactNode } from "react";

import { SkeletonSwap } from "metabase/common/components/Skeletons";

import S from "./DashCardCrossfade.module.css";

type DashCardCrossfadeProps = {
  /** Only dashboard cards are revealed whole; elsewhere they show as is. */
  enabled: boolean;
  loading: boolean;
  /** The card's title row, if it has one. */
  header: ReactNode;
  /** The chart-shaped skeleton the card shows while its query runs. */
  loadingView: ReactNode;
  /** Whatever the card shows once its query is done. */
  children: ReactNode;
};

/**
 * Reveals a dashboard card's body as one unit once its query is done and its
 * chart has drawn. The card's title row is the same before and after, so it
 * stays in place throughout, and its link and menu work while the card loads.
 */
export function DashCardCrossfade({
  enabled,
  loading,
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

  return (
    <>
      {header}
      <SkeletonSwap
        loading={loading}
        className={S.root}
        skeleton={<div className={S.chart}>{loadingView}</div>}
      >
        {children}
      </SkeletonSwap>
    </>
  );
}
