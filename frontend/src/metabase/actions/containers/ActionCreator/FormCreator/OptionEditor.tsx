import { useDisclosure } from "@mantine/hooks";
import { useEffect, useState } from "react";
import { t } from "ttag";

import { Box, Button, Icon, Popover, Stack, UnstyledButton } from "metabase/ui";
import type { FieldType, FieldValueOptions } from "metabase-types/api";

import S from "./OptionEditor.module.css";

const optionsToText = (options: FieldValueOptions) => options.join("\n");
export const textToOptions = (text: string): FieldValueOptions => {
  const options = text
    .trim()
    .split("\n")
    .map((option) => option.trim())
    .filter(Boolean);
  const uniqueOptions = [...new Set(options)];

  return uniqueOptions;
};

function transformOptionsIfNeeded(
  options: FieldValueOptions,
  fieldType: FieldType,
) {
  if (fieldType === "number") {
    return options.map((option) => Number(option));
  }

  return options;
}

function getValidationError(options: FieldValueOptions, fieldType: FieldType) {
  if (fieldType !== "number") {
    return;
  }

  const isValid = options.every((option) => !Number.isNaN(option));

  return isValid ? undefined : t`Invalid number format`;
}

export interface OptionEditorProps {
  fieldType: FieldType;
  options: FieldValueOptions;
  onChange: (options: FieldValueOptions) => void;
}

export const OptionPopover = ({
  fieldType,
  options,
  onChange,
}: OptionEditorProps) => {
  const savedText = optionsToText(options);
  const [text, setText] = useState(savedText);
  const [error, setError] = useState<string | null>(null);
  const [isOpened, { open, close, toggle }] = useDisclosure(false);

  const hasOptions = text.length > 0;
  const isDirty = text !== savedText;
  const hasError = Boolean(error);
  const canSave = hasOptions && isDirty && !hasError;

  useEffect(() => {
    setText(savedText);
    setError(null);
  }, [fieldType, savedText]);

  const handleTextChange = (e: React.ChangeEvent<HTMLTextAreaElement>) => {
    setText(e.target.value);
    if (hasError) {
      setError(null);
    }
  };

  const handleSave = () => {
    setError(null);

    const nextOptions = transformOptionsIfNeeded(
      textToOptions(text),
      fieldType,
    );
    const error = getValidationError(nextOptions, fieldType);

    if (error) {
      setError(error);
    } else {
      setText(optionsToText(nextOptions));
      onChange(nextOptions);
      close();
    }
  };

  return (
    <Popover
      opened={isOpened}
      onChange={(nextOpened) => (nextOpened ? open() : close())}
      position="bottom-end"
      trapFocus
    >
      <Popover.Target>
        <UnstyledButton onClick={toggle}>
          <Icon name="list" size={20} tooltip={t`Change options`} />
        </UnstyledButton>
      </Popover.Target>
      <Popover.Dropdown maw={400}>
        <Stack p="lg" gap="sm">
          <textarea
            className={S.textarea}
            value={text}
            onChange={handleTextChange}
            placeholder={t`Enter one option per line`}
          />
          <Box className={S.addMorePrompt} opacity={hasOptions ? 1 : 0}>
            {t`Press enter to add another option`}
          </Box>
          {hasError && (
            <Box ta="center" fz="md" c="feedback-negative">
              {error}
            </Box>
          )}
          <Button disabled={!canSave} onClick={handleSave}>
            {t`Save`}
          </Button>
        </Stack>
      </Popover.Dropdown>
    </Popover>
  );
};
