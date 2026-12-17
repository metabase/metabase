import { useDisclosure } from "@mantine/hooks";
import cx from "classnames";
import { type ReactNode, useMemo } from "react";

import { NotebookActionButton } from "metabase/querying/notebook/components/NotebookStep/NotebookActionButton";
import StepS from "metabase/querying/notebook/components/NotebookStep/NotebookStep.module.css";
import { NotebookStepPreview } from "metabase/querying/notebook/components/NotebookStep/NotebookStepPreview";
import { Box, Flex, rem } from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import * as Lib from "metabase-lib";

import { SidebarSection } from "./EntitySidebar";

const STAGE_INDEX = 0;

/** The play button and its margin, right of a section's block. */
export const PLAY_BUTTON_SPACE = rem(40);

/**
 * V8 notebook picker: a side panel section like a question's step. The label
 * has the block's colour, and play shows the query's first rows up to here.
 */
export function NotebookSection({
  label,
  color,
  query,
  previewUpTo,
  children,
}: {
  label: string;
  color: ColorName;
  /** Null while there's nothing to preview. */
  query: Lib.Query | null;
  /** The last part of the query the preview includes. */
  previewUpTo: Lib.ClauseType;
  children: ReactNode;
}) {
  const [isPreviewOpen, { open: openPreview, close: closePreview }] =
    useDisclosure(false);
  const step = useMemo(
    () => ({
      stageIndex: STAGE_INDEX,
      previewQuery: query
        ? Lib.previewQuery(query, STAGE_INDEX, previewUpTo, null)
        : null,
    }),
    [query, previewUpTo],
  );
  const canPreview = step.previewQuery != null;

  return (
    <SidebarSection label={label} labelColor={color}>
      <Flex align="center">
        <Box flex={1} miw={0}>
          {children}
        </Box>
        {/* Through Box, as in NotebookStep: that's what leaves the icon without a background. */}
        <Box
          className={cx(StepS.PreviewButton, {
            [StepS.noPreviewButton]: !canPreview || isPreviewOpen,
          })}
          component={NotebookActionButton}
          icon="play"
          title="Preview"
          color="text-disabled"
          onClick={openPreview}
        />
      </Flex>
      {canPreview && isPreviewOpen && (
        <NotebookStepPreview step={step} onClose={closePreview} />
      )}
    </SidebarSection>
  );
}
