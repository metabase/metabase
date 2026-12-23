import { useState } from "react";

import {
  Button,
  Group,
  Icon,
  Stack,
  Text,
  TextInput,
  UnstyledButton,
} from "metabase/ui";

export function BackButton({ onClick }: { onClick: () => void }) {
  return (
    <UnstyledButton onClick={onClick}>
      <Group gap="xs" c="text-secondary" wrap="nowrap">
        <Icon name="chevronleft" size={12} />
        <Text size="sm" c="inherit">
          Back
        </Text>
      </Group>
    </UnstyledButton>
  );
}

/** V7: a new measure's or segment's name, prefilled, and Save to library. */
export function SaveForm({
  initialName,
  onBack,
  onCancel,
  onSave,
}: {
  initialName: string;
  onBack: () => void;
  onCancel: (isEscape: boolean) => void;
  onSave: (name: string) => void | Promise<void>;
}) {
  const [name, setName] = useState(initialName);
  const [isSaving, setIsSaving] = useState(false);
  const canSave = name.trim() !== "" && !isSaving;

  const save = async () => {
    if (!canSave) {
      return;
    }
    setIsSaving(true);
    await onSave(name.trim());
    setIsSaving(false);
  };

  return (
    <Stack gap="sm">
      <BackButton onClick={onBack} />
      <TextInput
        aria-label="Name"
        value={name}
        data-autofocus
        onFocus={(event) => event.currentTarget.select()}
        onChange={(event) => setName(event.currentTarget.value)}
        onKeyDown={(event) => {
          if (event.key === "Enter") {
            event.preventDefault();
            save();
          } else if (event.key === "Escape") {
            event.preventDefault();
            onCancel(true);
          }
        }}
      />
      <Group justify="flex-end">
        <Button
          variant="filled"
          disabled={!canSave}
          loading={isSaving}
          onClick={save}
        >
          Save to library
        </Button>
      </Group>
    </Stack>
  );
}
