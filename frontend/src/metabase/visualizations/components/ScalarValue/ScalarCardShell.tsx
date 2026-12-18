/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { Children, type ReactNode, useState } from "react";

import { Markdown } from "metabase/common/components/Markdown";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { Box, Stack, Tooltip } from "metabase/ui";
import { getRootFontScale } from "metabase/visualizations/lib/scalar_utils";
import type {
  VisualizationPassThroughProps,
  VisualizationProps,
} from "metabase/visualizations/types";

import { useCardTitleLink } from "../legend/card-title-link";

import { ScalarActionButtons } from "./ScalarActionButtons";
import { ScalarTitle } from "./ScalarTitle";
import { ScalarWrapper } from "./ScalarValue";
import S from "./ScalarValue.module.css";
import { type ScalarSizeTier, getScalarSizeTier } from "./sizing";

const TOOLTIP_MAX_WIDTH = "22em";
// The line height of the description's Markdown paragraphs.
const DESCRIPTION_LINE_HEIGHT = "1.57em";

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
  const isCompact = tier.size < 200;
  const rootFontScale = getRootFontScale();
  const availableWidth = Math.max(width - 2 * tier.xPadding * rootFontScale, 0);

  const tc = useTranslateContent();
  const title: string | null | undefined =
    showTitle && !hideTitle ? tc(settings["card.title"]) : null;
  const isEditingDashboard = isDashboard && isEditing;
  const description: string | null | undefined =
    title && !isEditingDashboard ? tc(settings["card.description"]) : null;

  const [isTitleTruncated, setIsTitleTruncated] = useState(false);

  const canSelectTitle =
    onChangeCardAndRun != null &&
    (!isVisualizerCard || Children.count(titleMenuItems) === 1);
  const titleTarget = useCardTitleLink()?.target;
  const handleSelectTitle = () =>
    onChangeCardAndRun?.({
      nextCard: (visualizerRawSeries ?? rawSeries)[0].card,
    });

  const titleElement = title ? (
    <ScalarTitle
      size={isCompact ? "sm" : "md"}
      maxLines={wrapsTitle && !isCompact ? 2 : 1}
      icon={headerIcon}
      getHref={
        titleTarget != null
          ? () => titleTarget.href
          : canSelectTitle
            ? getHref
            : undefined
      }
      onSelectTitle={
        titleTarget?.onOpen ?? (canSelectTitle ? handleSelectTitle : undefined)
      }
      onTruncatedChange={setIsTitleTruncated}
    >
      {title}
    </ScalarTitle>
  ) : null;

  return {
    tier,
    rootFontScale,
    availableWidth,
    titleElement,
    description,
    truncatedTitle: isTitleTruncated ? title : null,
  };
}

interface ScalarCardShellProps {
  tier: ScalarSizeTier;
  actionButtons: ReactNode;
  description?: string | null;
  truncatedTitle?: string | null;
  children: ReactNode;
}

export function ScalarCardShell({
  tier,
  actionButtons,
  description,
  truncatedTitle,
  children,
}: ScalarCardShellProps) {
  // A title above a description takes its line height, and a blank line apart.
  const titleSpacing = description ? DESCRIPTION_LINE_HEIGHT : undefined;

  return (
    <Tooltip
      disabled={!truncatedTitle && !description}
      yieldToOthers
      maw={TOOLTIP_MAX_WIDTH}
      label={
        <>
          {truncatedTitle && (
            <Box lh={titleSpacing} mb={titleSpacing}>
              {truncatedTitle}
            </Box>
          )}
          {description && (
            <Markdown dark compact disallowHeading unstyleLinks lineClamp={8}>
              {description}
            </Markdown>
          )}
        </>
      }
    >
      <ScalarWrapper
        className={S.describedCard}
        xPadding={tier.xPadding}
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
