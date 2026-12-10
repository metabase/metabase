import { t } from "ttag";

import {
  ActionIcon,
  Box,
  Button,
  Card,
  Divider,
  Group,
  Icon,
  SegmentedControl,
  Stack,
  Text,
  TextInput,
} from "metabase/ui";

import { DataTestSection } from "../DataTestSection";

import { DataTestFixturePicker } from "./DataTestFixturePicker";
import { DataTestRowsEditor } from "./DataTestRowsEditor";
import { DataTestSqlEditor } from "./DataTestSqlEditor";
import {
  type DataTestInputDraft,
  type DataTestInputFormat,
  getInputTableName,
  getNewInputDraft,
} from "./drafts";

type DataTestInputsEditorProps = {
  description: string;
  inputs: DataTestInputDraft[];
  onChange: (inputs: DataTestInputDraft[]) => void;
};

export function DataTestInputsEditor({
  description,
  inputs,
  onChange,
}: DataTestInputsEditorProps) {
  const updateInput = (key: string, input: DataTestInputDraft) =>
    onChange(inputs.map((current) => (current.key === key ? input : current)));

  return (
    <DataTestSection label={t`Inputs`} description={description}>
      {inputs.map((input, index) => (
        <DataTestInputEditor
          key={input.key}
          input={input}
          index={index}
          onChange={(newInput) => updateInput(input.key, newInput)}
          onRemove={() =>
            onChange(inputs.filter((current) => current.key !== input.key))
          }
        />
      ))}
      <Group>
        <Button
          leftSection={<Icon name="add" />}
          onClick={() => onChange([...inputs, getNewInputDraft()])}
        >
          {t`Add input`}
        </Button>
      </Group>
    </DataTestSection>
  );
}

type DataTestInputEditorProps = {
  input: DataTestInputDraft;
  index: number;
  onChange: (input: DataTestInputDraft) => void;
  onRemove: () => void;
};

function getFormatOptions(): { value: DataTestInputFormat; label: string }[] {
  return [
    { value: "rows", label: t`Rows` },
    { value: "sql", label: t`SQL` },
    { value: "fixture", label: t`Test fixture` },
  ];
}

function isInputFormat(value: string): value is DataTestInputFormat {
  return value === "rows" || value === "sql" || value === "fixture";
}

function DataTestInputEditor({
  input,
  index,
  onChange,
  onRemove,
}: DataTestInputEditorProps) {
  const tableName = getInputTableName(input);
  const label = tableName !== "" ? tableName : t`Input ${index + 1}`;

  return (
    <Card withBorder p={0} aria-label={label} data-testid="data-test-input">
      <Stack gap="md" px="lg" py="md">
        <Group gap="sm" wrap="nowrap" align="flex-end">
          <Icon name="table2" c="core-brand" mb="sm" />
          <TextInput
            label={t`Schema`}
            placeholder={t`Optional`}
            w={180}
            value={input.schema}
            onChange={(event) =>
              onChange({ ...input, schema: event.target.value })
            }
          />
          <TextInput
            label={t`Table`}
            placeholder="orders"
            flex={1}
            value={input.tableName}
            onChange={(event) =>
              onChange({ ...input, tableName: event.target.value })
            }
          />
          <ActionIcon
            aria-label={t`Remove ${label}`}
            mb="sm"
            onClick={onRemove}
          >
            <Icon name="trash" />
          </ActionIcon>
        </Group>
        <Group gap="sm">
          <Text c="text-secondary">{t`Data from`}</Text>
          <SegmentedControl
            aria-label={t`Data source of ${label}`}
            data={getFormatOptions()}
            value={input.format}
            onChange={(value) => {
              if (isInputFormat(value)) {
                onChange({ ...input, format: value });
              }
            }}
          />
        </Group>
        {input.format === "fixture" && (
          <DataTestFixturePicker
            label={t`Test fixture of ${label}`}
            fixtureId={input.fixtureId}
            onChange={(fixtureId) => onChange({ ...input, fixtureId })}
          />
        )}
      </Stack>
      {input.format === "rows" && (
        <>
          <Divider />
          <DataTestRowsEditor
            label={t`Rows of ${label}`}
            rows={input.rows}
            onChange={(rows) => onChange({ ...input, rows })}
          />
        </>
      )}
      {input.format === "sql" && (
        <>
          <Divider />
          <Box>
            <DataTestSqlEditor
              label={t`Query of ${label}`}
              value={input.sql}
              placeholder={t`SELECT 1 AS id`}
              onChange={(sql) => onChange({ ...input, sql })}
            />
          </Box>
        </>
      )}
    </Card>
  );
}
