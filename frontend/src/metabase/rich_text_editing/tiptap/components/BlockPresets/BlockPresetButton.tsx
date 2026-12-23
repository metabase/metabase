import cx from "classnames";
import { type ComponentPropsWithoutRef, forwardRef } from "react";

import { Box, Icon, UnstyledButton } from "metabase/ui";

import S from "./BlockPresets.module.css";
import type { BlockPreset } from "./utils";

type BlockPresetButtonProps = {
  preset: Pick<BlockPreset, "label" | "icon" | "text">;
} & ComponentPropsWithoutRef<"button">;

export const BlockPresetButton = forwardRef<
  HTMLButtonElement,
  BlockPresetButtonProps
>(function BlockPresetButton({ preset, className, ...rest }, ref) {
  return (
    <UnstyledButton
      ref={ref}
      aria-label={preset.label}
      {...rest}
      // Menu.Target and Popover.Target pass their own class name to the button.
      className={cx(S.button, className)}
    >
      {preset.icon ? (
        <Icon name={preset.icon} size={16} c="inherit" />
      ) : preset.text ? (
        <Box component="span" className={S.iconText} aria-hidden>
          {preset.text}
        </Box>
      ) : null}
      {preset.label}
    </UnstyledButton>
  );
});
