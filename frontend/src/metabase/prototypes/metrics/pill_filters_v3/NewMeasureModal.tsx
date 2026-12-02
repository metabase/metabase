import { useState } from "react";

import {
  skipToken,
  useCreateMeasureMutation,
  useGetTableQueryMetadataQuery,
  useListDatabasesQuery,
  useListTablesQuery,
} from "metabase/api";
import { useMetadataProvider } from "metabase/metadata-store";
import {
  Button,
  Group,
  Icon,
  Modal,
  Select,
  Stack,
  Text,
  TextInput,
} from "metabase/ui";
import * as Lib from "metabase-lib";
import type { DatasetQuery, Table } from "metabase-types/api";

import { COLUMNS, MEASURE_TABLES } from "../explorer_v3/catalog";

const STAGE = 0;

const OPERATORS = [
  { value: "count", label: "Count of rows" },
  { value: "sum", label: "Sum of" },
  { value: "avg", label: "Average of" },
  { value: "distinct", label: "Number of distinct values of" },
];

function buildDefinition(
  provider: Lib.MetadataProvider,
  table: Table,
  shortName: string,
  columnName: string | null,
): DatasetQuery | null {
  const tableMetadata = Lib.tableOrCardMetadata(provider, table.id);
  if (!tableMetadata) {
    return null;
  }
  const query = Lib.queryFromTableOrCardMetadata(provider, tableMetadata);
  const operator = Lib.availableAggregationOperators(query, STAGE).find(
    (candidate) =>
      Lib.displayInfo(query, STAGE, candidate).shortName === shortName,
  );
  if (!operator) {
    return null;
  }
  if (columnName == null) {
    return Lib.toJsQuery(
      Lib.aggregate(query, STAGE, Lib.aggregationClause(operator)),
    );
  }
  const column = Lib.aggregationOperatorColumns(operator).find((candidate) => {
    const info = Lib.displayInfo(query, STAGE, candidate);
    return info.displayName === columnName && info.isFromJoin !== true;
  });
  return column
    ? Lib.toJsQuery(
        Lib.aggregate(query, STAGE, Lib.aggregationClause(operator, column)),
      )
    : null;
}

/**
 * New measure from the definition bar: a named aggregation on one table,
 * saved to the Sample Database for real so the chart can run it.
 */
export function NewMeasureModal({
  table: tableName,
  initialName,
  onClose,
  onCreated,
}: {
  table: string;
  initialName: string;
  onClose: () => void;
  onCreated: (measureId: string) => void;
}) {
  const [name, setName] = useState(initialName);
  const [operator, setOperator] = useState("sum");
  const [column, setColumn] = useState<string | null>(null);
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const { data: databases } = useListDatabasesQuery();
  const sample = databases?.data.find((database) => database.is_sample);
  const { data: tables = [] } = useListTablesQuery(
    sample ? { dbId: sample.id } : skipToken,
  );
  const table = tables.find(
    (candidate) =>
      candidate.db_id === sample?.id && candidate.display_name === tableName,
  );
  useGetTableQueryMetadataQuery(table ? { id: table.id } : skipToken);
  const provider = useMetadataProvider(sample?.id ?? null);
  const [createMeasure] = useCreateMeasureMutation();

  const needsColumn = operator !== "count";
  const columns = COLUMNS.filter(
    (candidate) =>
      candidate.table === tableName &&
      candidate.via == null &&
      (operator === "distinct" || candidate.kind === "number"),
  ).map((candidate) => candidate.column);
  const canSave =
    name.trim() !== "" &&
    table != null &&
    (!needsColumn || (column != null && columns.includes(column)));

  const handleSave = async () => {
    if (!table) {
      return;
    }
    const definition = buildDefinition(
      provider,
      table,
      operator,
      needsColumn ? column : null,
    );
    if (!definition) {
      setError("Couldn’t build this measure.");
      return;
    }
    setIsSaving(true);
    const result = await createMeasure({ name: name.trim(), definition });
    setIsSaving(false);
    if (result.error || !result.data) {
      setError("Couldn’t save this measure.");
      return;
    }
    MEASURE_TABLES[name.trim()] = tableName;
    onCreated(`measure:${result.data.id}`);
  };

  return (
    <Modal opened onClose={onClose} title="New measure" size="md">
      <Stack gap="md">
        <Group gap="xs" c="text-secondary">
          <Icon name="table" />
          <Text c="inherit">
            On the <strong>{tableName}</strong> table
          </Text>
        </Group>
        <TextInput
          label="Name"
          placeholder="Like Revenue"
          value={name}
          onChange={(event) => setName(event.currentTarget.value)}
          data-autofocus
        />
        <Group gap="sm" align="flex-end" wrap="nowrap">
          <Select
            label="Aggregation"
            flex={1}
            data={OPERATORS}
            value={operator}
            onChange={(value) => value && setOperator(value)}
          />
          {needsColumn && (
            <Select
              flex={1}
              placeholder="Pick a field"
              data={columns}
              value={column}
              onChange={setColumn}
            />
          )}
        </Group>
        <Text size="sm" c={error ? "feedback-negative" : "text-secondary"}>
          {error ??
            `Saved with the ${tableName} table, so any metric can use it.`}
        </Text>
        <Group justify="flex-end" gap="sm">
          <Button onClick={onClose}>Cancel</Button>
          <Button
            variant="filled"
            disabled={!canSave}
            loading={isSaving}
            onClick={handleSave}
          >
            Save and add
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
