import { type MouseEvent, useState } from "react";
import { t } from "ttag";

import { PrototypeIcon } from "metabase/prototype";
import { useDispatch } from "metabase/redux";
import { Box, Button, Text, UnstyledButton } from "metabase/ui";
import type { DashCardId } from "metabase-types/api";

import {
  DIMENSION_ICONS,
  DIMENSION_TYPES,
  toColumnLabel,
} from "../CardQuerySidebar/CardDataEditor";
import { PickerPopover } from "../CardQuerySidebar/PickerMenu";
import { applyCardDraft } from "../CardQuerySidebar/actions";
import {
  type CardDraft,
  getBreakoutLabel,
  getBreakoutType,
  getGroupingChoices,
  getXAxisChoiceKey,
  setXAxis,
} from "../CardQuerySidebar/card-draft";

import S from "./DropConfirmation.module.css";
import { usePendingDrop } from "./PendingDrop";

const SMALL_ICON_SIZE = 12;
const MENU_OFFSET = 4;
const MENU_WIDTH = 300;

// The card under the confirmation is not clicked, dragged or right-clicked through it
const stopPropagation = (event: MouseEvent) => event.stopPropagation();

/**
 * PROTOTYPE ("Drop confirmation"): shown over a card that something from the "Add" side panel
 * was dropped on, before the two are merged. It asks what the merged card is grouped by, which
 * is the chart's x-axis: the grouping the merge would use by default, or any column of the
 * card's series. "Done" merges them.
 * Figma: "Replace the visualizer", node 205:26826.
 */
export function DropConfirmation({ dashcardId }: { dashcardId: DashCardId }) {
  const { pendingDrop, setPendingDrop } = usePendingDrop();
  if (pendingDrop?.dashcardId !== dashcardId) {
    return null;
  }
  return (
    <Box
      className={S.Overlay}
      data-testid="drop-confirmation"
      onMouseDown={stopPropagation}
      onClick={stopPropagation}
      onContextMenu={stopPropagation}
    >
      <GroupingForm
        dashcardId={dashcardId}
        draft={pendingDrop.draft}
        onDone={() => setPendingDrop(null)}
      />
    </Box>
  );
}

function GroupingForm({
  dashcardId,
  draft: mergedDraft,
  onDone,
}: {
  dashcardId: DashCardId;
  /** The card with what was dropped on it, grouped as the merge does by default */
  draft: CardDraft;
  onDone: () => void;
}) {
  const dispatch = useDispatch();
  const [draft, setDraft] = useState(mergedDraft);
  const [isOpen, setIsOpen] = useState(false);

  const choices = getGroupingChoices(mergedDraft);
  const items = DIMENSION_TYPES.flatMap((type) =>
    choices
      .filter((choice) => choice.type === type)
      .map((choice) => ({
        key: choice.key,
        ...toColumnLabel(choice.label),
        icon: DIMENSION_ICONS[type].menu,
      })),
  );
  const [xAxis] = draft.breakouts;

  return (
    <Box className={S.Form}>
      <Box className={S.Field}>
        <Text className={S.Label} id="drop-confirmation-label">
          {t`Group by`}
        </Text>
        <PickerPopover
          isOpen={isOpen}
          offset={MENU_OFFSET}
          width={MENU_WIDTH}
          sections={[{ key: "columns", items }]}
          selectedKey={getXAxisChoiceKey(draft)}
          onOpenChange={setIsOpen}
          onPick={(key) => {
            const choice = choices.find((choice) => choice.key === key);
            if (choice != null) {
              setDraft(setXAxis(mergedDraft, choice.series, choice.column));
            }
          }}
        >
          <UnstyledButton
            className={S.Select}
            role="combobox"
            aria-expanded={isOpen}
            aria-labelledby="drop-confirmation-label"
            data-active={isOpen || undefined}
            onClick={() => setIsOpen((isOpen) => !isOpen)}
          >
            {xAxis != null && (
              <PrototypeIcon
                name={DIMENSION_ICONS[getBreakoutType(draft, xAxis)].small}
                size={SMALL_ICON_SIZE}
              />
            )}
            <Text className={S.SelectValue}>
              {xAxis == null ? t`Nothing` : getBreakoutLabel(draft, xAxis)}
            </Text>
            <PrototypeIcon name="expand_small" size={SMALL_ICON_SIZE} />
          </UnstyledButton>
        </PickerPopover>
      </Box>
      <Button
        fullWidth
        variant="light"
        onClick={() => {
          dispatch(applyCardDraft({ dashcardId, draft }));
          onDone();
        }}
      >{t`Done`}</Button>
    </Box>
  );
}
