import cx from "classnames";

import { Box, Icon, Popover, Stack } from "metabase/ui";

import ExplorerS from "../../explorer_v3/Explorer.module.css";
import { CustomExpressionPlaceholder } from "../CustomExpressionPlaceholder";

import S from "./MeasurePopover.module.css";

const EXPRESSION_WIDTH = 560;

/**
 * V7 custom expression 2: Custom expression on the draft's table opens
 * iteration 6's Ask AI / expression block in a popover under the pill.
 * Mocked: Escape or a click outside drops the draft.
 */
export function ExpressionPopover({
  table,
  onBack,
  onCancel,
}: {
  table: string;
  /** Back to the draft's function step, on the same table. */
  onBack: () => void;
  onCancel: (isEscape: boolean) => void;
}) {
  return (
    <Popover
      opened
      position="bottom-start"
      offset={6}
      shadow="md"
      trapFocus
      returnFocus={false}
      closeOnEscape={false}
      onDismiss={() => onCancel(false)}
    >
      <Popover.Target>
        <span className={cx(ExplorerS.pill, S.ghost)}>{table}</span>
      </Popover.Target>
      <Popover.Dropdown
        p="sm"
        tabIndex={-1}
        onKeyDown={(event) => {
          if (event.key === "Escape") {
            event.preventDefault();
            event.stopPropagation();
            onCancel(true);
          }
        }}
      >
        <Stack gap="xs">
          {/* The same muted Back row as the other steps' suggestions. */}
          <button
            className={cx(ExplorerS.option, ExplorerS.optionMuted)}
            onClick={onBack}
          >
            <Icon name="chevronleft" className={ExplorerS.optionIcon} />
            <span className={ExplorerS.optionLabel}>Back</span>
          </button>
          <Box w={EXPRESSION_WIDTH}>
            <CustomExpressionPlaceholder />
          </Box>
        </Stack>
      </Popover.Dropdown>
    </Popover>
  );
}
