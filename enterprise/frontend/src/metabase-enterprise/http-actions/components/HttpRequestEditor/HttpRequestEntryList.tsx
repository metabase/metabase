import { t } from "ttag";

import { ActionIcon, Button, Group, Icon, Stack, Text } from "metabase/ui";

import type { Row } from "../../hooks/use-http-request-form";
import {
  ErrorList,
  TextField,
  useFormReadOnly,
  useRows,
} from "../HttpActionForm";

import { PlaceholderField } from "./PlaceholderInput";

const EMPTY_ROW: Row = { name: "", value: "" };

type AddEntryButtonProps = {
  /** The Formik path of the rows. */
  name: string;
  label: string;
};

export function AddEntryButton({ name, label }: AddEntryButtonProps) {
  const { add } = useRows<Row>(name);
  return (
    <Button leftSection={<Icon name="add" />} onClick={() => add(EMPTY_ROW)}>
      {label}
    </Button>
  );
}

type HttpRequestEntryListProps = {
  /** The Formik path of the rows, where their errors are too: a row's at `name[i]`, and the list's under `name`. */
  name: string;
  nameLabel: string;
  valueLabel: string;
  namePlaceholder: string;
  valuePlaceholder: string;
  emptyMessage: string;
  placeholderOptions: readonly string[];
};

/** Rows of a name and a value: query parameters, headers or form fields. */
export function HttpRequestEntryList({
  name,
  nameLabel,
  valueLabel,
  namePlaceholder,
  valuePlaceholder,
  emptyMessage,
  placeholderOptions,
}: HttpRequestEntryListProps) {
  const { rows, remove } = useRows<Row>(name);
  const readOnly = useFormReadOnly();

  return (
    <Stack gap="sm">
      {rows.length === 0 && <Text c="text-secondary">{emptyMessage}</Text>}
      {rows.map((row, index) => (
        <Group key={index} gap="sm" wrap="nowrap" align="flex-start">
          <TextField
            name={`${name}[${index}].name`}
            errorKey={`${name}[${index}]`}
            flex={1}
            placeholder={namePlaceholder}
            autoFocus={!readOnly && row.name === "" && row.value === ""}
            aria-label={nameLabel}
          />
          <PlaceholderField
            name={`${name}[${index}].value`}
            flex={1}
            placeholder={valuePlaceholder}
            placeholderOptions={placeholderOptions}
            aria-label={valueLabel}
          />
          {!readOnly && (
            <ActionIcon
              variant="subtle"
              aria-label={t`Remove`}
              onClick={() => remove(index)}
            >
              <Icon name="close" />
            </ActionIcon>
          )}
        </Group>
      ))}
      <ErrorList prefix={name} withRows={false} />
    </Stack>
  );
}
