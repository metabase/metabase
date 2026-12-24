/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import cx from "classnames";
import type { ReactNode } from "react";
import { useCallback } from "react";

import CS from "metabase/css/core/index.css";
import type { IconProps } from "metabase/ui";
import type { OnChangeCardAndRun } from "metabase/visualizations/types";
import type {
  RawSeries,
  Series,
  TransformedSeries,
  VisualizationSettings,
} from "metabase-types/api";

import { LegendCaption } from "./legend/LegendCaption";

interface ChartCaptionProps {
  series: Series | null;
  settings: VisualizationSettings;
  icon?: IconProps | null;
  actionButtons?: ReactNode;
  hasInfoTooltip?: boolean;
  width?: number;
  getHref?: () => string | undefined;
  /** Whether the card is still loading, so its title can't link anywhere yet. */
  isHrefPending?: boolean;
  titleMenuItems?: React.ReactNode;
  onChangeCardAndRun?: OnChangeCardAndRun | null;
  visualizerRawSeries?: RawSeries;
}

const ChartCaption = ({
  series,
  visualizerRawSeries,
  settings,
  icon,
  actionButtons,
  hasInfoTooltip,
  onChangeCardAndRun,
  getHref,
  isHrefPending,
  width,
  titleMenuItems,
}: ChartCaptionProps) => {
  const title =
    settings["card.title"] ??
    series?.[0].card.visualization_settings["card.title"] ??
    series?.[0].card.name ??
    "";
  const description = settings["card.description"];
  const data =
    // Unjustified type cast. FIXME
    visualizerRawSeries ?? (series as TransformedSeries)._raw ?? series;
  const card = data?.[0].card;
  const cardIds = new Set(data?.map((s) => s.card.id) ?? []);
  const canSelectTitle = cardIds.size === 1 && onChangeCardAndRun;

  const handleSelectTitle = useCallback(() => {
    if (card) {
      onChangeCardAndRun?.({ nextCard: card });
    }
  }, [card, onChangeCardAndRun]);

  return (
    <LegendCaption
      className={cx(CS.mx1, CS.flexNoShrink)}
      title={title}
      description={description}
      getHref={canSelectTitle ? getHref : undefined}
      isHrefPending={isHrefPending}
      icon={icon}
      actionButtons={actionButtons}
      hasInfoTooltip={hasInfoTooltip}
      onSelectTitle={canSelectTitle ? handleSelectTitle : undefined}
      width={width}
      titleMenuItems={titleMenuItems}
    />
  );
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default ChartCaption;
