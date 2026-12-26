import type { Ref } from "react";
import { t } from "ttag";

import { Button, Group, Loader } from "metabase/ui";

type StopGenerationButtonProps = {
  ref?: Ref<HTMLButtonElement>;
  onStop: () => void;
};

export function StopGenerationButton({
  ref,
  onStop,
}: StopGenerationButtonProps) {
  return (
    <Group gap="lg" wrap="nowrap">
      <Loader
        type="dots"
        size="xs"
        color="text-secondary"
        role="status"
        aria-label={t`Loading`}
      />
      <Button
        ref={ref}
        size="sm"
        variant="subtle"
        color="neutral"
        onClick={onStop}
      >
        {t`Stop`}
      </Button>
    </Group>
  );
}
