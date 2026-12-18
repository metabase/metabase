import { useMemo } from "react";
import { t } from "ttag";

import { DataTestSection } from "metabase/common/data-studio/components/DataTestSection";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Card,
  Ellipsified,
  Text,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import type { ActionTest, WritebackParameter } from "metabase-types/api";

import { formatValue } from "../../../utils";

type ActionTestParametersSectionProps = {
  readonly parameters: NonNullable<ActionTest["parameters"]>;
  readonly actionParameters?: readonly WritebackParameter[];
};

type ParameterValue = NonNullable<ActionTest["parameters"]>[string];

type ParameterEntry = {
  id: string;
  name: string;
  value: ParameterValue;
};

function getParameterName(
  key: string,
  actionParameters: readonly WritebackParameter[],
) {
  const parameter =
    actionParameters.find((parameter) => parameter.id === key) ??
    actionParameters.find((parameter) => parameter.slug === key);
  return parameter?.name ?? key;
}

export function ActionTestParametersSection({
  parameters,
  actionParameters = [],
}: ActionTestParametersSectionProps) {
  const entries = useMemo(
    () =>
      Object.entries(parameters).map(([key, value]) => ({
        id: key,
        name: getParameterName(key, actionParameters),
        value,
      })),
    [parameters, actionParameters],
  );

  return (
    <DataTestSection
      label={t`Parameters`}
      description={t`The action runs with these values. A parameter left out takes its default.`}
    >
      <Card withBorder p={0}>
        {entries.length > 0 ? (
          <ParametersTable entries={entries} />
        ) : (
          <Text c="text-secondary" px="lg" py="md">
            {t`This test sets no parameter values.`}
          </Text>
        )}
      </Card>
    </DataTestSection>
  );
}

type ParameterValueCellProps = {
  readonly value: ParameterValue;
};

function ParameterValueCell({ value }: ParameterValueCellProps) {
  if (value === null) {
    return (
      <Text c="text-secondary" fs="italic" data-testid="null-parameter-value">
        {String(value)}
      </Text>
    );
  }
  return <Ellipsified>{formatValue(value)}</Ellipsified>;
}

type ParametersTableProps = {
  readonly entries: ParameterEntry[];
};

function ParametersTable({ entries }: ParametersTableProps) {
  const columns = useMemo(
    (): TreeTableColumnDef<ParameterEntry>[] => [
      {
        id: "name",
        accessorKey: "name",
        header: t`Parameter`,
        minWidth: 120,
        cell: ({ row }) => <Ellipsified>{row.original.name}</Ellipsified>,
      },
      {
        id: "value",
        accessorKey: "value",
        header: t`Value`,
        minWidth: 120,
        cell: ({ row }) => <ParameterValueCell value={row.original.value} />,
      },
    ],
    [],
  );

  const instance = useTreeTableInstance({
    data: entries,
    columns,
    getNodeId: (entry) => entry.id,
  });

  return (
    <TreeTable instance={instance} static ariaLabel={t`Parameter values`} />
  );
}
