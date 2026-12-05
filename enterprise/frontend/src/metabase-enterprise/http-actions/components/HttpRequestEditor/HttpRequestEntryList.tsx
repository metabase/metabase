import { Text } from "metabase/ui";

import type { Row } from "../../hooks/use-http-request-form";
import { FormRowList, TextField, useFormReadOnly } from "../HttpActionForm";

import { PlaceholderField } from "./PlaceholderInput";

export const EMPTY_ROW: Row = { name: "", value: "" };

type HttpRequestEntryListProps = {
  /** The Formik path of the rows. */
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
  const readOnly = useFormReadOnly();

  return (
    <FormRowList<Row>
      name={name}
      empty={<Text c="text-secondary">{emptyMessage}</Text>}
      renderRow={(row, key) => (
        <>
          <TextField
            name={`${key}.name`}
            errorKey={key}
            flex={1}
            placeholder={namePlaceholder}
            autoFocus={!readOnly && row.name === "" && row.value === ""}
            aria-label={nameLabel}
          />
          <PlaceholderField
            name={`${key}.value`}
            flex={1}
            placeholder={valuePlaceholder}
            placeholderOptions={placeholderOptions}
            aria-label={valueLabel}
          />
        </>
      )}
    />
  );
}
