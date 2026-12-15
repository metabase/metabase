import { t } from "ttag";

import { Button } from "metabase/ui";

import type { ExpressionDraftAction } from "../../../notebook/components/ExpressionStep/InlineExpressionEditor/use-expression-draft";

const ACTION_MIN_WIDTH = 64;

type DraftActionButtonProps = {
  action: ExpressionDraftAction;
  isApplying: boolean;
  onCancel: () => void;
  onRun: () => void;
  onDone: () => void;
};

export function DraftActionButton({
  action,
  isApplying,
  onCancel,
  onRun,
  onDone,
}: DraftActionButtonProps) {
  if (action === "cancel") {
    return (
      <Button size="sm" variant="subtle" color="neutral" onClick={onCancel}>
        {t`Cancel`}
      </Button>
    );
  }

  const isRun = action === "run";
  return (
    <Button
      size="sm"
      variant="light"
      miw={ACTION_MIN_WIDTH}
      disabled={isApplying}
      onClick={isRun ? onRun : onDone}
    >
      {isRun ? t`Run` : t`Done`}
    </Button>
  );
}
