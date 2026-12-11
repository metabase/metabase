import type { ReactNode } from "react";
import { t } from "ttag";

import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { Box, Button, Group, Icon, Menu, Stack, Text } from "metabase/ui";
import type { IconName } from "metabase-types/api";

export type DataTestEditorChoice<T extends string> = {
  value: T;
  label: string;
  icon: IconName;
  description?: string;
};

type DataTestEditorCardHeaderProps<T extends string> = {
  icon: IconName;
  label: string;
  removeLabel: string;
  choicesLabel: string;
  choices: DataTestEditorChoice<T>[];
  value: T;
  children: ReactNode;
  onChoose: (value: T) => void;
  onRemove: () => void;
};

export function DataTestEditorCardHeader<T extends string>({
  icon,
  label,
  removeLabel,
  choicesLabel,
  choices,
  value,
  children,
  onChoose,
  onRemove,
}: DataTestEditorCardHeaderProps<T>) {
  const currentChoice = choices.find((choice) => choice.value === value);

  return (
    <Group gap="sm" px="lg" py="md" wrap="nowrap">
      <Icon name={icon} c="core-brand" />
      <Box flex={1} miw={0}>
        {children}
      </Box>
      {currentChoice !== undefined && (
        <Text c="text-secondary" style={{ whiteSpace: "nowrap" }}>
          {currentChoice.label}
        </Text>
      )}
      <Menu position="bottom-end">
        <Menu.Target>
          <MoreMenuButton aria-label={t`Options of ${label}`} />
        </Menu.Target>
        <Menu.Dropdown maw={360}>
          {choices.length > 1 && (
            <>
              <Menu.Label>{choicesLabel}</Menu.Label>
              {choices.map((choice) => (
                <Menu.Item
                  key={choice.value}
                  leftSection={<Icon name={choice.icon} />}
                  rightSection={
                    choice.value === value ? <Icon name="check" /> : null
                  }
                  onClick={() => onChoose(choice.value)}
                >
                  <DataTestEditorChoiceText choice={choice} />
                </Menu.Item>
              ))}
              <Menu.Divider />
            </>
          )}
          <Menu.Item
            c="feedback-negative"
            leftSection={<Icon name="trash" />}
            onClick={onRemove}
          >
            {removeLabel}
          </Menu.Item>
        </Menu.Dropdown>
      </Menu>
    </Group>
  );
}

type DataTestEditorAddMenuProps<T extends string> = {
  label: string;
  choicesLabel: string;
  choices: DataTestEditorChoice<T>[];
  onAdd: (value: T) => void;
};

export function DataTestEditorAddMenu<T extends string>({
  label,
  choicesLabel,
  choices,
  onAdd,
}: DataTestEditorAddMenuProps<T>) {
  const [onlyChoice] = choices;
  const button = (
    <Button
      variant="subtle"
      leftSection={<Icon name="add" />}
      onClick={
        choices.length === 1 && onlyChoice !== undefined
          ? () => onAdd(onlyChoice.value)
          : undefined
      }
    >
      {label}
    </Button>
  );

  if (choices.length === 1) {
    return <Group>{button}</Group>;
  }

  return (
    <Group>
      <Menu position="bottom-start">
        <Menu.Target>{button}</Menu.Target>
        <Menu.Dropdown maw={360}>
          <Menu.Label>{choicesLabel}</Menu.Label>
          {choices.map((choice) => (
            <Menu.Item
              key={choice.value}
              leftSection={<Icon name={choice.icon} />}
              onClick={() => onAdd(choice.value)}
            >
              <DataTestEditorChoiceText choice={choice} />
            </Menu.Item>
          ))}
        </Menu.Dropdown>
      </Menu>
    </Group>
  );
}

function DataTestEditorChoiceText<T extends string>({
  choice,
}: {
  choice: DataTestEditorChoice<T>;
}) {
  if (choice.description === undefined) {
    return choice.label;
  }
  return (
    <Stack gap={2}>
      <Text inherit>{choice.label}</Text>
      <Text c="text-secondary" fz="sm">
        {choice.description}
      </Text>
    </Stack>
  );
}
