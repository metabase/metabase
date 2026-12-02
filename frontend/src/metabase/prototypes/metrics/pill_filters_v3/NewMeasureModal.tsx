import { useMemo, useState } from "react";

import {
  skipToken,
  useCreateMeasureMutation,
  useGetTableQueryMetadataQuery,
  useListDatabasesQuery,
  useListTablesQuery,
} from "metabase/api";
import { useMetadataProvider } from "metabase/metadata-store";
import { MeasureAggregationPicker } from "metabase/querying/measures";
import {
  Button,
  Group,
  Icon,
  Modal,
  Stack,
  Text,
  TextInput,
} from "metabase/ui";
import * as Lib from "metabase-lib";

import { MEASURE_TABLES } from "../explorer_v3/catalog";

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
  const [query, setQuery] = useState<Lib.Query | null>(null);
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

  const baseQuery = useMemo(() => {
    const tableMetadata = table
      ? Lib.tableOrCardMetadata(provider, table.id)
      : null;
    return tableMetadata
      ? Lib.queryFromTableOrCardMetadata(provider, tableMetadata)
      : null;
  }, [provider, table]);
  const currentQuery = query ?? baseQuery;
  const hasAggregation =
    currentQuery != null && Lib.aggregations(currentQuery, -1).length > 0;
  const canSave = name.trim() !== "" && hasAggregation;

  const handleSave = async () => {
    if (!currentQuery) {
      return;
    }
    const definition = Lib.toJsQuery(currentQuery);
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
        <Stack gap="xs" mt="md">
          <Text fw="bold">Definition</Text>
          {currentQuery ? (
            <MeasureAggregationPicker
              query={currentQuery}
              onChange={setQuery}
            />
          ) : (
            <Text c="text-secondary">Loading…</Text>
          )}
        </Stack>
        {error && (
          <Text size="sm" c="feedback-negative">
            {error}
          </Text>
        )}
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
