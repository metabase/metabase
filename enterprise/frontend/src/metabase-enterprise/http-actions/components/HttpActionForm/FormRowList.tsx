import type { ReactNode } from "react";
import { t } from "ttag";

import { ActionIcon, Button, Group, Icon, Stack } from "metabase/ui";

import { ErrorList } from "./ErrorList";
import { useFormReadOnly, useRows } from "./HttpActionFormFields";

type AddRowButtonProps<Row> = {
  /** The Formik path of the rows. */
  name: string;
  row: Row;
  label: string;
};

/** Adds `row` to the rows at `name`; nothing while the form is read-only. */
export function AddRowButton<Row>({
  name,
  row,
  label,
}: AddRowButtonProps<Row>) {
  const { add } = useRows<Row>(name);
  const readOnly = useFormReadOnly();
  if (readOnly) {
    return null;
  }
  return (
    <Button leftSection={<Icon name="add" />} onClick={() => add(row)}>
      {label}
    </Button>
  );
}

type FormRowListProps<Row> = {
  /** The Formik path of the rows, where their errors are too: a row's at `name[i]`, and the list's under `name`. */
  name: string;
  /** What shows while there are no rows. */
  empty: ReactNode;
  /** What shows above the rows, such as the names of their inputs. */
  header?: ReactNode;
  /** The inputs of a row, in a line; `key` is the row's Formik path. */
  renderRow: (row: Row, key: string) => ReactNode;
  /** What shows under a row's inputs. */
  renderBelowRow?: (row: Row, key: string) => ReactNode;
};

/** The rows at `name`, each with a remove button while the form isn't read-only, and the errors of the list. */
export function FormRowList<Row>({
  name,
  empty,
  header,
  renderRow,
  renderBelowRow,
}: FormRowListProps<Row>) {
  const { rows, remove } = useRows<Row>(name);
  const readOnly = useFormReadOnly();

  return (
    <Stack gap="sm">
      {rows.length === 0 ? empty : header}
      {rows.map((row, index) => {
        const key = `${name}[${index}]`;
        return (
          <Stack key={index} gap="xs">
            <Group gap="sm" wrap="nowrap" align="flex-start">
              {renderRow(row, key)}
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
            {renderBelowRow?.(row, key)}
          </Stack>
        );
      })}
      <ErrorList prefix={name} withRows={false} />
    </Stack>
  );
}
