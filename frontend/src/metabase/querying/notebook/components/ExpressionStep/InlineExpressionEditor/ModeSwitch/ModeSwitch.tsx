import cx from "classnames";
import type { ReactNode } from "react";
import { t } from "ttag";

import { Icon, Tooltip, UnstyledButton } from "metabase/ui";

import type { EditorMode } from "../use-ask-ai";

import S from "./ModeSwitch.module.css";
import AiSparkleIcon from "./ai-sparkle.svg?component";

const ICON_SIZE = 12;

type ModeSwitchProps = {
  mode: EditorMode;
  disabled: boolean;
  onChange: (mode: EditorMode) => void;
};

/**
 * The switch between the Ask AI prompt and the code, on the left edge of the editor.
 *
 * Ask AI uses the single sparkle of the design. The shared `sparkles` icon has two.
 */
export function ModeSwitch({ mode, disabled, onChange }: ModeSwitchProps) {
  const options: { value: EditorMode; label: string; icon: ReactNode }[] = [
    {
      value: "ai",
      label: t`Ask AI`,
      icon: <AiSparkleIcon width={ICON_SIZE} height={ICON_SIZE} aria-hidden />,
    },
    {
      value: "code",
      label: t`Write an expression`,
      icon: <Icon name="function" size={ICON_SIZE} />,
    },
  ];

  return (
    <div className={S.modeSwitch} role="radiogroup" aria-label={t`Mode`}>
      {options.map((option) => {
        const isSelected = mode === option.value;
        return (
          <Tooltip key={option.value} label={option.label}>
            <UnstyledButton
              className={cx(S.option, { [S.selected]: isSelected })}
              role="radio"
              aria-label={option.label}
              aria-checked={isSelected}
              disabled={disabled}
              onClick={() => !isSelected && onChange(option.value)}
            >
              {option.icon}
            </UnstyledButton>
          </Tooltip>
        );
      })}
    </div>
  );
}
