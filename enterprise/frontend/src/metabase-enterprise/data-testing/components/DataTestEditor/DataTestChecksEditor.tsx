import { t } from "ttag";

import { Card, Divider, TextInput } from "metabase/ui";

import type { DataTestCheckKind, DataTestEditorOptions } from "../../types";
import { DataTestSection } from "../DataTestSection";

import E from "./DataTestEditor.module.css";
import {
  DataTestEditorAddMenu,
  DataTestEditorCardHeader,
  type DataTestEditorChoice,
} from "./DataTestEditorCardHeader";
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
  const kindChoices = getCheckKindChoices(options.checkKinds);
  const updateCheck = (key: string, check: DataTestCheckDraft) =>
    onChange(checks.map((current) => (current.key === key ? check : current)));

  return (
    <DataTestSection
      label={options.getChecksLabel()}
      description={options.getChecksDescription()}
      action={
        <DataTestEditorAddMenu
          label={t`Add check`}
          choicesLabel={t`Check type`}
          choices={kindChoices}
          onAdd={(kind) =>
            onChange([
              ...checks,
              { ...getNewCheckDraft(options, checks.length), kind },
            ])
          }
        />
      }
    >
      {checks.map((check, index) => (
        <DataTestCheckEditor
          key={check.key}
          check={check}
          index={index}
          kindChoices={kindChoices}
          sqlPlaceholder={options.getCheckSqlPlaceholder()}
          onChange={(newCheck) => updateCheck(check.key, newCheck)}
          onRemove={() =>
            onChange(checks.filter((current) => current.key !== check.key))
          }
        />
      ))}
    </DataTestSection>
  );
}

function getCheckKindChoices(
  kinds: readonly DataTestCheckKind[],
): DataTestEditorChoice<DataTestCheckKind>[] {
  return kinds.map((kind) => {
    switch (kind) {
      case "rows":
        return {
          value: kind,
          label: t`Must hold exactly these rows`,
          icon: "table2",
          description: t`Compared in the columns listed, in any order.`,
        };
      case "sql":
        return {
          value: kind,
          label: t`Must hold exactly the rows of a query`,
          icon: "sql",
          description: t`Compared in the columns the query returns, in any order.`,
        };
      case "empty":
        return {
          value: kind,
          label: t`This query must return no rows`,
          icon: "sql",
        };
    }
  });
}

type DataTestCheckEditorProps = {
  check: DataTestCheckDraft;
  index: number;
  kindChoices: DataTestEditorChoice<DataTestCheckKind>[];
  sqlPlaceholder: string;
  onChange: (check: DataTestCheckDraft) => void;
  onRemove: () => void;
};

function DataTestCheckEditor({
  check,
  index,
  kindChoices,
  sqlPlaceholder,
  onChange,
  onRemove,
}: DataTestCheckEditorProps) {
  const label = check.name.trim() !== "" ? check.name : t`Check ${index + 1}`;

  return (
    <Card
      shadow="none"
      withBorder
      p={0}
      aria-label={label}
      data-testid="data-test-check"
    >
      <DataTestEditorCardHeader
        icon="list"
        label={label}
        removeLabel={t`Remove check`}
        choicesLabel={t`Check type`}
        choices={kindChoices}
        value={check.kind}
        onChoose={(kind) => onChange({ ...check, kind })}
        onRemove={onRemove}
      >
        <TextInput
          aria-label={t`Check name`}
          placeholder={t`Check name`}
          fw="bold"
          classNames={{ input: E.inlineInput }}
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
