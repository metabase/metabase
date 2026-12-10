import { t } from "ttag";

import { Button, Group, Loader } from "metabase/ui";

type StopGenerationButtonProps = {
  onStop: () => void;
};

/** The loader while AI generates a formula, and the button that stops it. */
export function StopGenerationButton({ onStop }: StopGenerationButtonProps) {
  return (
    <Group gap="lg" wrap="nowrap">
      <Loader
        type="dots"
        size="xs"
        color="text-secondary"
        role="status"
        aria-label={t`Loading`}
      />
      <Button size="sm" variant="subtle" color="neutral" onClick={onStop}>
        {t`Stop`}
      </Button>
    </Group>
  );
}
