import type { ReactNode } from "react";
import { t } from "ttag";

import { Button } from "../../buttons/Button";
import { Loader } from "../../feedback/Loader";
import { Icon } from "../../icons/Icon";

export type TestRunAction =
  | {
      label?: string;
      onRun: () => void;
      disabled?: boolean;
      loading?: boolean;
      outcome?: "passed" | "failed";
    }
  | { button: ReactNode };

const BUTTON_STATES = {
  passed: { icon: "check", color: "positive" },
  failed: { icon: "warning", color: "negative" },
  idle: { icon: "play_outlined", color: undefined },
} as const;

export function TestRunButton({ action }: { action: TestRunAction }) {
  if ("button" in action) {
    return action.button;
  }
  const state = BUTTON_STATES[action.outcome ?? "idle"];
  return (
    <Button
      type="button"
      variant="filled"
      data-testid="run-button"
      color={state.color}
      disabled={action.disabled || action.loading}
      aria-busy={action.loading}
      leftSection={
        action.loading ? (
          <Loader size="sm" />
        ) : (
          <Icon name={state.icon} aria-hidden />
        )
      }
      onClick={action.onRun}
    >
      {action.label ?? t`Run now`}
    </Button>
  );
}
