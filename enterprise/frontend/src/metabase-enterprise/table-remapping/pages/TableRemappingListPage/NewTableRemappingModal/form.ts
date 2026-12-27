import * as Yup from "yup";

import { hasFeature } from "metabase/databases";
import * as Errors from "metabase/utils/errors";
import type { CreateTableRemappingRequest, Database } from "metabase-types/api";

export type NewTableRemappingValues = {
  databaseId: string | null;
  fromSchema: string | null;
  fromTableName: string | null;
  toSchema: string | null;
  toTableName: string | null;
};

export const INITIAL_VALUES: NewTableRemappingValues = {
  databaseId: null,
  fromSchema: null,
  fromTableName: null,
  toSchema: null,
  toTableName: null,
};

export function findDatabase(
  databases: Database[],
  databaseId: string | null,
): Database | undefined {
  return databases.find(({ id }) => String(id) === databaseId);
}

export function getValidationSchema(databases: Database[]) {
  const hasSchemas = (databaseId: string | null) => {
    const database = findDatabase(databases, databaseId);
    return database != null && hasFeature(database, "schemas");
  };
  const schemaName = Yup.string()
    .nullable()
    .when("databaseId", {
      is: hasSchemas,
      then: (schema) => schema.required(Errors.required),
    });

  return Yup.object({
    databaseId: Yup.string().nullable().required(Errors.required),
    fromSchema: schemaName,
    fromTableName: Yup.string().nullable().required(Errors.required),
    toSchema: schemaName,
    toTableName: Yup.string().nullable().required(Errors.required),
  });
}

export function getCreateRequest(
  values: NewTableRemappingValues,
): CreateTableRemappingRequest {
  return {
    database_id: Number(values.databaseId),
    from_schema: values.fromSchema,
    from_table_name: values.fromTableName ?? "",
    to_schema: values.toSchema,
    to_table_name: values.toTableName ?? "",
  };
}
