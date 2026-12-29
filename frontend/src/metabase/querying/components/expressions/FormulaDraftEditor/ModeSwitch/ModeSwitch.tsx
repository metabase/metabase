import cx from "classnames";
import type { KeyboardEvent, ReactNode } from "react";
import { t } from "ttag";

import { Flex, Icon, Tooltip, UnstyledButton } from "metabase/ui";

import type { CustomExpressionMode } from "../analytics";

import S from "./ModeSwitch.module.css";
import AiSparkleIcon from "./ai-sparkle.svg?component";

const ICON_SIZE = 12;

const ARROW_KEY_STEPS: Record<string, number | undefined> = {
  ArrowUp: -1,
  ArrowLeft: -1,
  ArrowDown: 1,
  ArrowRight: 1,
};

type ModeSwitchProps = {
  mode: CustomExpressionMode;
  disabled: boolean;
  onChange: (mode: CustomExpressionMode) => void;
};

/** Ask AI uses the single sparkle of the design, because the shared `sparkles` icon has two. */
export function ModeSwitch({ mode, disabled, onChange }: ModeSwitchProps) {
  const options: {
    value: CustomExpressionMode;
    label: string;
    icon: ReactNode;
  }[] = [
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

  const handleKeyDown = (event: KeyboardEvent<HTMLButtonElement>) => {
    const step = ARROW_KEY_STEPS[event.key];
    if (step === undefined) {
      return;
    }
    event.preventDefault();
    const index = options.findIndex((option) => option.value === mode);
    const nextIndex = (index + step + options.length) % options.length;
    onChange(options[nextIndex].value);
  };

  return (
    <Flex
      className={S.modeSwitch}
      direction="column"
      w="2rem"
      role="radiogroup"
      aria-label={t`Mode`}
    >
      {options.map((option) => {
        const isSelected = mode === option.value;
        return (
          <Tooltip key={option.value} label={option.label}>
            <UnstyledButton
              className={cx(S.option, { [S.selected]: isSelected })}
              role="radio"
              aria-label={option.label}
              aria-checked={isSelected}
              tabIndex={isSelected ? 0 : -1}
              disabled={disabled}
              onClick={() => {
                if (!isSelected) {
                  onChange(option.value);
                }
              }}
              onKeyDown={handleKeyDown}
            >
              {option.icon}
            </UnstyledButton>
          </Tooltip>
        );
      })}
    </Flex>
  );
}
