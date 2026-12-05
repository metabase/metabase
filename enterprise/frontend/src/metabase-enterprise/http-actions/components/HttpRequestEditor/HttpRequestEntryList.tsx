import { t } from "ttag";

import {
  ActionIcon,
  Button,
  Group,
  Icon,
  Stack,
  Text,
  TextInput,
} from "metabase/ui";

import type {
  HttpActionEntry,
  HttpActionErrors,
} from "../../hooks/use-http-action-draft";

import { PlaceholderInput } from "./PlaceholderInput";

const EMPTY_ENTRY: HttpActionEntry = { name: "", value: "" };

type AddEntryButtonProps = {
  label: string;
  entries: HttpActionEntry[];
  onChange: (entries: HttpActionEntry[]) => void;
};

export function AddEntryButton({
  label,
  entries,
  onChange,
}: AddEntryButtonProps) {
  return (
    <Button
      leftSection={<Icon name="add" />}
      onClick={() => onChange([...entries, EMPTY_ENTRY])}
    >
      {label}
    </Button>
  );
}

type HttpRequestEntryListProps = {
  entries: HttpActionEntry[];
  /** The key of the list among `errors`; a row's errors are at `errorKey[i]`. */
  errorKey: string;
  errors: HttpActionErrors;
  nameLabel: string;
  valueLabel: string;
  namePlaceholder: string;
  valuePlaceholder: string;
  emptyMessage: string;
  placeholderOptions: readonly string[];
  readOnly: boolean;
  onChange: (entries: HttpActionEntry[]) => void;
};

export function HttpRequestEntryList({
  entries,
  errorKey,
  errors,
  nameLabel,
  valueLabel,
  namePlaceholder,
  valuePlaceholder,
  emptyMessage,
  placeholderOptions,
  readOnly,
  onChange,
}: HttpRequestEntryListProps) {
  const handleEntryChange = (index: number, entry: HttpActionEntry) => {
    onChange(entries.map((other, i) => (i === index ? entry : other)));
  };

  const handleEntryRemove = (index: number) => {
    onChange(entries.filter((_entry, i) => i !== index));
  };

  if (entries.length === 0) {
    return <Text c="text-secondary">{emptyMessage}</Text>;
  }

  return (
    <Stack gap="sm">
      {entries.map((entry, index) => (
        <Group key={index} gap="sm" wrap="nowrap" align="flex-start">
          <TextInput
            flex={1}
            value={entry.name}
            placeholder={namePlaceholder}
            error={errors[`${errorKey}[${index}]`]}
            disabled={readOnly}
            autoFocus={!readOnly && entry.name === "" && entry.value === ""}
            aria-label={nameLabel}
            onChange={(event) =>
              handleEntryChange(index, { ...entry, name: event.target.value })
            }
          />
          <PlaceholderInput
            flex={1}
            value={entry.value}
            placeholder={valuePlaceholder}
            placeholderOptions={placeholderOptions}
            disabled={readOnly}
            aria-label={valueLabel}
            onChange={(value) => handleEntryChange(index, { ...entry, value })}
          />
          {!readOnly && (
            <ActionIcon
              variant="subtle"
              aria-label={t`Remove`}
              onClick={() => handleEntryRemove(index)}
            >
              <Icon name="close" />
            </ActionIcon>
          )}
        </Group>
      ))}
    </Stack>
  );
}
