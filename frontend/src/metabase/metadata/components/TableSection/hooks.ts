import { useElementSize } from "@mantine/hooks";
import { useState } from "react";

const BUTTONS_GAP = 16;
const LOADER_WIDTH = 16;
const FIELD_ORDER_PICKER_WIDTH = 136;

export const useResponsiveButtons = ({
  canSort,
  readOnly,
  isSorting,
  isUpdatingSorting,
}: {
  canSort: boolean;
  readOnly: boolean;
  isSorting: boolean;
  isUpdatingSorting: boolean;
}) => {
  const { ref: buttonsContainerRef, width: buttonsContainerWidth } =
    useElementSize();
  const [sortingButtonWidth, setSortingButtonWidth] = useState(0);
  const [requiredFilterButtonWidth, setRequiredFilterButtonWidth] = useState(0);
  const [syncButtonWidth, setSyncButtonWidth] = useState(0);
  const [doneButtonWidth, setDoneButtonWidth] = useState(0);
  const requiredWidth = getRequiredWidth();
  const isWidthInitialized =
    sortingButtonWidth +
      requiredFilterButtonWidth +
      syncButtonWidth +
      doneButtonWidth >
    0;
  const showButtonLabel = isWidthInitialized
    ? buttonsContainerWidth >= requiredWidth
    : true;

  function getRequiredWidth() {
    /* keep these conditions in sync with JSX in TableSection */

    let width = 0;

    if (isUpdatingSorting) {
      width += LOADER_WIDTH + BUTTONS_GAP;
    }

    if (isSorting) {
      width += FIELD_ORDER_PICKER_WIDTH + BUTTONS_GAP + doneButtonWidth;
    } else {
      width += syncButtonWidth;

      if (canSort) {
        width += sortingButtonWidth + BUTTONS_GAP;
      }

      if (!readOnly) {
        width += requiredFilterButtonWidth + BUTTONS_GAP;
      }
    }

    return width;
  }

  return {
    buttonsContainerRef,
    showButtonLabel,
    setDoneButtonWidth,
    setSortingButtonWidth,
    setRequiredFilterButtonWidth,
    setSyncButtonWidth,
  };
};
