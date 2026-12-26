/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { useField } from "formik";

import { useListDatabaseIdFieldsQuery } from "metabase/api";
import { FkTargetPicker } from "metabase/metadata/components";
import type { DatabaseId, DatasetColumn, FieldId } from "metabase-types/api";

interface Props {
  databaseId: DatabaseId;
  field: DatasetColumn;
  originalField: DatasetColumn | undefined;
  onChange: (value: FieldId | null) => void;
}

export const DatasetFieldMetadataFkTargetPicker = ({
  databaseId,
  field,
  originalField,
  onChange,
}: Props) => {
  const [formField, _meta, { setValue }] = useField("fk_target_field_id");
  const { data: idFields = [] } = useListDatabaseIdFieldsQuery({
    id: databaseId,
  });

  const handleChange = (value: FieldId | null) => {
    setValue(value);
    onChange(value);
  };

  return (
    <FkTargetPicker
      clearable
      comboboxProps={{
        width: 300,
      }}
      field={field}
      fw="bold"
      idFields={idFields}
      inheritedValue={originalField?.fk_target_field_id ?? null}
      value={formField.value}
      onChange={handleChange}
    />
  );
};
