import { t } from "ttag";
import _ from "underscore";

import { getOrGenerateFieldSettings } from "metabase/actions/hooks/use-action-form/utils";
import { sortActionParams } from "metabase/actions/utils";
import { Card, Group, Stack, Switch, Text, TextInput } from "metabase/ui";
import type {
  ActionTestParameterValue,
  ActionTestParameters,
  WritebackAction,
  WritebackParameter,
} from "metabase-types/api";

import { parseNumberText } from "../../../components/DataTestEditor";
import { DataTestSection } from "../../../components/DataTestSection";

type ActionTestParametersEditorProps = {
  readonly action: WritebackAction;
  readonly parameters: ActionTestParameters;
  readonly onChange: (parameters: ActionTestParameters) => void;
};

type ParameterEntry = {
  readonly key: string;
  readonly name: string;
  readonly isNumber: boolean;
};

export function ActionTestParametersEditor({
  action,
  parameters,
  onChange,
}: ActionTestParametersEditorProps) {
  const entries = getParameterEntries(action, parameters);

  const handleToggle = (key: string, isSet: boolean) =>
    onChange(isSet ? { ...parameters, [key]: null } : _.omit(parameters, key));

  const handleValueChange = (entry: ParameterEntry, text: string) =>
    onChange({ ...parameters, [entry.key]: parseParameterValue(entry, text) });

  return (
    <DataTestSection
      label={t`Parameters`}
      description={t`The action runs with these values. A parameter left out takes its default.`}
    >
      <Card withBorder px="lg" py="md">
        {entries.length > 0 ? (
          <Stack gap="md">
            {entries.map((entry) => {
              const isSet = Object.hasOwn(parameters, entry.key);
              return (
                <Group key={entry.key} gap="md" wrap="nowrap">
                  <Switch
                    w={240}
                    label={entry.name}
                    checked={isSet}
                    onChange={(event) =>
                      handleToggle(entry.key, event.currentTarget.checked)
                    }
                  />
                  <TextInput
                    flex={1}
                    aria-label={t`Value of ${entry.name}`}
                    placeholder={isSet ? "null" : t`Default`}
                    disabled={!isSet}
                    value={getParameterText(parameters[entry.key])}
                    onChange={(event) =>
                      handleValueChange(entry, event.target.value)
                    }
                  />
                </Group>
              );
            })}
          </Stack>
        ) : (
          <Text c="text-secondary">{t`This action takes no parameters.`}</Text>
        )}
      </Card>
    </DataTestSection>
  );
}

function getParameterEntries(
  action: WritebackAction,
  parameters: ActionTestParameters,
): ParameterEntry[] {
  const actionParameters = action.parameters ?? [];
  const fieldSettings = getOrGenerateFieldSettings(
    actionParameters,
    action.visualization_settings?.fields,
  );
  const visibleParameters = actionParameters
    .filter((parameter) => !fieldSettings[parameter.id]?.hidden)
    .sort(sortActionParams({ fields: fieldSettings }));
  const knownKeys = new Set(
    visibleParameters.flatMap((parameter) => [parameter.id, parameter.slug]),
  );
  const knownEntries = visibleParameters.map((parameter) => ({
    key: getParameterKey(parameter, parameters),
    name: fieldSettings[parameter.id]?.title || parameter.name,
    isNumber: fieldSettings[parameter.id]?.fieldType === "number",
  }));
  const unknownEntries = Object.keys(parameters)
    .filter((key) => !knownKeys.has(key))
    .map((key) => ({ key, name: key, isNumber: false }));

  return [...knownEntries, ...unknownEntries];
}

function getParameterKey(
  parameter: WritebackParameter,
  parameters: ActionTestParameters,
) {
  return Object.hasOwn(parameters, parameter.id)
    ? parameter.id
    : parameter.slug;
}

function getParameterText(value: ActionTestParameterValue | undefined) {
  return value === null || value === undefined ? "" : String(value);
}

function parseParameterValue(
  entry: ParameterEntry,
  text: string,
): ActionTestParameterValue {
  if (text === "") {
    return null;
  }
  return (entry.isNumber ? parseNumberText(text) : undefined) ?? text;
}
