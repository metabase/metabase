import { t } from "ttag";

import {
  ActionIcon,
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

import type { DataTestCheckKind, DataTestEditorOptions } from "../../types";
import { DataTestSection } from "../DataTestSection";

import { DataTestRowsEditor } from "./DataTestRowsEditor";
import { DataTestSqlEditor } from "./DataTestSqlEditor";
import { type DataTestCheckDraft, getNewCheckDraft } from "./drafts";

type DataTestChecksEditorProps = {
  options: DataTestEditorOptions;
  checks: DataTestCheckDraft[];
  onChange: (checks: DataTestCheckDraft[]) => void;
};

export function DataTestChecksEditor({
  options,
  checks,
  onChange,
}: DataTestChecksEditorProps) {
  const updateCheck = (key: string, check: DataTestCheckDraft) =>
    onChange(checks.map((current) => (current.key === key ? check : current)));

  return (
    <DataTestSection
      label={options.getChecksLabel()}
      description={options.getChecksDescription()}
    >
      {checks.map((check, index) => (
        <DataTestCheckEditor
          key={check.key}
          check={check}
          index={index}
          checkKinds={options.checkKinds}
          sqlPlaceholder={options.getCheckSqlPlaceholder()}
          onChange={(newCheck) => updateCheck(check.key, newCheck)}
          onRemove={() =>
            onChange(checks.filter((current) => current.key !== check.key))
          }
        />
      ))}
      <Group>
        <Button
          leftSection={<Icon name="add" />}
          onClick={() =>
            onChange([...checks, getNewCheckDraft(options, checks.length)])
          }
        >
          {t`Add check`}
        </Button>
      </Group>
    </DataTestSection>
  );
}

function getCheckKindLabel(kind: DataTestCheckKind) {
  switch (kind) {
    case "rows":
      return t`Equals rows`;
    case "sql":
      return t`Equals a query`;
    case "empty":
      return t`Query returns no rows`;
  }
}

function getCheckKindDescription(kind: DataTestCheckKind) {
  switch (kind) {
    case "rows":
      return t`The output must hold exactly these rows, in any order.`;
    case "sql":
      return t`The output must hold exactly the rows this query returns, in any order.`;
    case "empty":
      return t`This query must return no rows.`;
  }
}

type DataTestCheckEditorProps = {
  check: DataTestCheckDraft;
  index: number;
  checkKinds: readonly DataTestCheckKind[];
  sqlPlaceholder: string;
  onChange: (check: DataTestCheckDraft) => void;
  onRemove: () => void;
};

function DataTestCheckEditor({
  check,
  index,
  checkKinds,
  sqlPlaceholder,
  onChange,
  onRemove,
}: DataTestCheckEditorProps) {
  const label = check.name.trim() !== "" ? check.name : t`Check ${index + 1}`;

  return (
    <Card withBorder p={0} aria-label={label} data-testid="data-test-check">
      <Stack gap="md" px="lg" py="md">
        <Group gap="sm" wrap="nowrap" align="flex-end">
          <Icon name="list" c="core-brand" mb="sm" />
          <TextInput
            label={t`Check name`}
            flex={1}
            value={check.name}
            onChange={(event) =>
              onChange({ ...check, name: event.target.value })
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
        {checkKinds.length > 1 && (
          <Group gap="sm">
            <Text c="text-secondary">{t`Kind`}</Text>
            <SegmentedControl
              aria-label={t`Kind of ${label}`}
              data={checkKinds.map((kind) => ({
                value: kind,
                label: getCheckKindLabel(kind),
              }))}
              value={check.kind}
              onChange={(value) => {
                const kind = checkKinds.find(
                  (checkKind) => checkKind === value,
                );
                if (kind !== undefined) {
                  onChange({ ...check, kind });
                }
              }}
            />
          </Group>
        )}
        <Text c="text-secondary">{getCheckKindDescription(check.kind)}</Text>
      </Stack>
      <Divider />
      {check.kind === "rows" ? (
        <DataTestRowsEditor
          label={t`Expected rows of ${label}`}
          rows={check.rows}
          onChange={(rows) => onChange({ ...check, rows })}
        />
      ) : (
        <DataTestSqlEditor
          label={t`Query of ${label}`}
          value={check.sql}
          placeholder={sqlPlaceholder}
          onChange={(sql) => onChange({ ...check, sql })}
        />
      )}
    </Card>
  );
}
