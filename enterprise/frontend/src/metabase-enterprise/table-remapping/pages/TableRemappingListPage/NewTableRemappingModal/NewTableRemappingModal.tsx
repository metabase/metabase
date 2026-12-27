import { useFormikContext } from "formik";
import { useMemo } from "react";
import { t } from "ttag";

import {
  skipToken,
  useListDatabaseSchemaTablesQuery,
  useListDatabaseSchemasQuery,
  useListSyncableDatabaseSchemasQuery,
} from "metabase/api";
import { getIsDefaultWorktree } from "metabase/common/remote-sync/selectors";
import { hasFeature } from "metabase/databases";
import { getEngineNativeType } from "metabase/databases/utils/engine";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSelect,
  FormSubmitButton,
} from "metabase/forms";
import { useSelector } from "metabase/redux";
import { Button, FocusTrap, Modal, Stack, Text } from "metabase/ui";
import { useCreateTableRemappingMutation } from "metabase-enterprise/api";
import type { Database } from "metabase-types/api";

import { CreatableFormSelect } from "./CreatableFormSelect";
import {
  INITIAL_VALUES,
  type NewTableRemappingValues,
  findDatabase,
  getCreateRequest,
  getValidationSchema,
} from "./form";

type NewTableRemappingModalProps = {
  databases: Database[];
  onClose: () => void;
};

export function NewTableRemappingModal({
  databases,
  onClose,
}: NewTableRemappingModalProps) {
  const [createTableRemapping] = useCreateTableRemappingMutation();
  const sqlDatabases = useMemo(
    () =>
      databases.filter(({ engine }) => getEngineNativeType(engine) === "sql"),
    [databases],
  );
  const validationSchema = useMemo(
    () => getValidationSchema(sqlDatabases),
    [sqlDatabases],
  );

  const handleSubmit = async (values: NewTableRemappingValues) => {
    await createTableRemapping(getCreateRequest(values)).unwrap();
    onClose();
  };

  return (
    <Modal title={t`New table remapping`} opened onClose={onClose}>
      <FocusTrap.InitialFocus />
      <FormProvider
        initialValues={INITIAL_VALUES}
        validationSchema={validationSchema}
        onSubmit={handleSubmit}
      >
        <NewTableRemappingForm databases={sqlDatabases} onClose={onClose} />
      </FormProvider>
    </Modal>
  );
}

type NewTableRemappingFormProps = {
  databases: Database[];
  onClose: () => void;
};

function NewTableRemappingForm({
  databases,
  onClose,
}: NewTableRemappingFormProps) {
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);
  const { values, setValues, setFieldValue } =
    useFormikContext<NewTableRemappingValues>();
  const database = findDatabase(databases, values.databaseId);

  const handleDatabaseChange = (databaseId: string) => {
    setValues({ ...INITIAL_VALUES, databaseId });
  };

  const handleFromSchemaChange = () => {
    setFieldValue("fromTableName", null);
  };

  const handleToSchemaChange = () => {
    setFieldValue("toTableName", null);
  };

  return (
    <Form>
      <Stack gap="lg">
        <Text>
          {isDefaultWorktree
            ? t`Everyone’s queries and transforms, except those in other worktrees, will use the replacement table instead of the original one. A transform that writes to the original will overwrite the replacement.`
            : t`Queries and transforms in this worktree will use the replacement table instead of the original one.`}
        </Text>
        <FormSelect
          name="databaseId"
          label={t`Database`}
          placeholder={t`Pick a database`}
          data={databases.map(({ id, name }) => ({
            value: String(id),
            label: name,
          }))}
          searchable
          onChange={handleDatabaseChange}
        />
        {database != null && (
          <TableFields
            key={database.id}
            database={database}
            fromSchema={values.fromSchema}
            toSchema={values.toSchema}
            onFromSchemaChange={handleFromSchemaChange}
            onToSchemaChange={handleToSchemaChange}
          />
        )}
      </Stack>
      <Modal.Footer>
        <FormErrorMessage flex={1} />
        <Button onClick={onClose}>{t`Cancel`}</Button>
        <FormSubmitButton label={t`Create remapping`} variant="filled" />
      </Modal.Footer>
    </Form>
  );
}

type TableFieldsProps = {
  database: Database;
  fromSchema: string | null;
  toSchema: string | null;
  onFromSchemaChange: () => void;
  onToSchemaChange: () => void;
};

function TableFields({
  database,
  fromSchema,
  toSchema,
  onFromSchemaChange,
  onToSchemaChange,
}: TableFieldsProps) {
  const hasSchemas = hasFeature(database, "schemas");
  const { data: schemas = [], isFetching: isFetchingSchemas } =
    useListDatabaseSchemasQuery(hasSchemas ? { id: database.id } : skipToken);
  const { data: syncableSchemas = [], isFetching: isFetchingSyncableSchemas } =
    useListSyncableDatabaseSchemasQuery(hasSchemas ? database.id : skipToken);

  return (
    <>
      {hasSchemas && (
        <CreatableFormSelect
          name="fromSchema"
          label={t`Original schema`}
          placeholder={t`Pick or type a schema`}
          data={schemas}
          isLoading={isFetchingSchemas}
          onChange={onFromSchemaChange}
        />
      )}
      <TableSelect
        key={`from-${fromSchema}`}
        name="fromTableName"
        label={t`Original table`}
        database={database}
        schema={fromSchema}
      />
      {hasSchemas && (
        <CreatableFormSelect
          name="toSchema"
          label={t`Replacement schema`}
          placeholder={t`Pick or type a schema`}
          data={syncableSchemas}
          isLoading={isFetchingSyncableSchemas}
          onChange={onToSchemaChange}
        />
      )}
      <TableSelect
        key={`to-${toSchema}`}
        name="toTableName"
        label={t`Replacement table`}
        database={database}
        schema={toSchema}
      />
    </>
  );
}

type TableSelectProps = {
  name: string;
  label: string;
  database: Database;
  schema: string | null;
};

function TableSelect({ name, label, database, schema }: TableSelectProps) {
  const { data: tables = [], isFetching } = useListDatabaseSchemaTablesQuery(
    hasFeature(database, "schemas") && schema == null
      ? skipToken
      : { id: database.id, schema: schema ?? "" },
  );

  return (
    <CreatableFormSelect
      name={name}
      label={label}
      placeholder={t`Pick or type a table`}
      data={tables.map(({ name }) => name)}
      isLoading={isFetching}
    />
  );
}
