/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { Children, type ReactNode } from "react";

import { Markdown } from "metabase/common/components/Markdown";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { Stack, Tooltip } from "metabase/ui";
import { getRootFontScale } from "metabase/visualizations/lib/scalar_utils";
import type {
  VisualizationPassThroughProps,
  VisualizationProps,
} from "metabase/visualizations/types";

import { ScalarActionButtons } from "./ScalarActionButtons";
import { ScalarTitle } from "./ScalarTitle";
import { ScalarWrapper } from "./ScalarValue";
import S from "./ScalarValue.module.css";
import { type ScalarSizeTier, getScalarSizeTier } from "./sizing";

const DESCRIPTION_TOOLTIP_MAX_WIDTH = "22em";

type ScalarCardProps = VisualizationProps & VisualizationPassThroughProps;

interface UseScalarCardShellOptions {
  hideTitle?: boolean;
  wrapsTitle?: boolean;
}

export function useScalarCardShell(
  {
    settings,
    width,
    showTitle,
    height,
    getHref,
    onChangeCardAndRun,
    isVisualizerCard,
    visualizerRawSeries,
    titleMenuItems,
    headerIcon,
    rawSeries,
    isDashboard,
    isEditing,
  }: ScalarCardProps,
  { hideTitle = false, wrapsTitle = false }: UseScalarCardShellOptions = {},
) {
  const tier = getScalarSizeTier(width, height);
  // Compact cards have no room below the title for a second line.
  const isCompact = tier.size < 200;
  const rootFontScale = getRootFontScale();
  const availableWidth = Math.max(width - 2 * tier.xPadding * rootFontScale, 0);

  const tc = useTranslateContent();
  const title = showTitle && !hideTitle ? tc(settings["card.title"]) : null;
  const description: string | null | undefined =
    isDashboard && isEditing ? null : tc(settings["card.description"]);

  const canSelectTitle =
    onChangeCardAndRun != null &&
    (!isVisualizerCard || Children.count(titleMenuItems) === 1);
  const handleSelectTitle = () =>
    onChangeCardAndRun?.({
      nextCard: (visualizerRawSeries ?? rawSeries)[0].card,
    });

  const titleElement = title ? (
    <ScalarTitle
      size={isCompact ? "sm" : "md"}
      maxLines={wrapsTitle && !isCompact ? 2 : 1}
      icon={headerIcon}
      getHref={canSelectTitle ? getHref : undefined}
      onSelectTitle={canSelectTitle ? handleSelectTitle : undefined}
    >
      {title}
    </ScalarTitle>
  ) : null;

  return {
    tier,
    rootFontScale,
    availableWidth,
    titleElement,
    description: title ? description : null,
  };
}

interface ScalarCardShellProps {
  tier: ScalarSizeTier;
  actionButtons: ReactNode;
  description?: string | null;
  children: ReactNode;
}

export function ScalarCardShell({
  tier,
  actionButtons,
  description,
  children,
}: ScalarCardShellProps) {
  return (
    <Tooltip
      disabled={!description}
      yieldToOthers
      maw={DESCRIPTION_TOOLTIP_MAX_WIDTH}
      label={
        description ? (
          <Markdown dark compact disallowHeading unstyleLinks lineClamp={8}>
            {description}
          </Markdown>
        ) : null
      }
    >
      <ScalarWrapper
        className={S.describedCard}
        xPadding={tier.xPadding}
        // The card is the tab stop that opens its description.
        tabIndex={description ? 0 : undefined}
      >
        <ScalarActionButtons tier={tier}>{actionButtons}</ScalarActionButtons>
        <Stack
          pos="relative"
          align="center"
          gap={tier.valueTitleGap}
          w="100%"
          data-testid="scalar-content"
        >
          {children}
        </Stack>
      </ScalarWrapper>
    </Tooltip>
  );
}
