import { t } from "ttag";

import {
  Button,
  Card,
  Divider,
  Group,
  Icon,
  Select,
  Text,
  TextInput,
  Tooltip,
} from "metabase/ui";

import type { DataTestCheckKind, DataTestEditorOptions } from "../../types";
import { DataTestSection } from "../DataTestSection";

import E from "./DataTestEditor.module.css";
import { DataTestEditorCardHeader } from "./DataTestEditorCardHeader";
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
          variant="subtle"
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
      return t`Must hold exactly these rows`;
    case "sql":
      return t`Must hold exactly the rows of a query`;
    case "empty":
      return t`This query must return no rows`;
  }
}

function getCheckKindDescription(kind: DataTestCheckKind) {
  switch (kind) {
    case "rows":
      return t`In the columns listed here, the output must hold exactly these rows, in any order. Other columns aren't compared.`;
    case "sql":
      return t`In the columns this query returns, the output must hold exactly the rows it returns, in any order. Other columns aren't compared.`;
    case "empty":
      return undefined;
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
  const kindDescription = getCheckKindDescription(check.kind);

  return (
    <Card withBorder p={0} aria-label={label} data-testid="data-test-check">
      <DataTestEditorCardHeader
        icon="list"
        removeLabel={t`Remove ${label}`}
        onRemove={onRemove}
        actions={
          <Group gap="xs" wrap="nowrap">
            {kindDescription !== undefined && (
              <Tooltip label={kindDescription} maw={320}>
                <Icon name="info" c="text-secondary" />
              </Tooltip>
            )}
            {checkKinds.length > 1 ? (
              <Select
                aria-label={t`Kind of ${label}`}
                size="sm"
                w={280}
                data={checkKinds.map((kind) => ({
                  value: kind,
                  label: getCheckKindLabel(kind),
                }))}
                value={check.kind}
                onChange={(kind) => {
                  if (kind !== null) {
                    onChange({ ...check, kind });
                  }
                }}
              />
            ) : (
              <Text c="text-secondary">{getCheckKindLabel(check.kind)}</Text>
            )}
          </Group>
        }
      >
        <TextInput
          aria-label={t`Check name`}
          placeholder={t`Check name`}
          fw="bold"
          classNames={{ input: E.inlineInput }}
          flex={1}
          value={check.name}
          onChange={(event) => onChange({ ...check, name: event.target.value })}
        />
      </DataTestEditorCardHeader>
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
