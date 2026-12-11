import { t } from "ttag";
import _ from "underscore";

import { getOrGenerateFieldSettings } from "metabase/actions/hooks/use-action-form/utils";
import { sortActionParams } from "metabase/actions/utils";
import { Card, Stack, Text, TextInput } from "metabase/ui";
import type {
  ActionTestParameterValue,
  ActionTestParameters,
  WritebackAction,
  WritebackParameter,
} from "metabase-types/api";

import {
  getCellText,
  parseNumberText,
} from "../../../components/DataTestEditor";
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
  readonly isOptional: boolean;
};

export function ActionTestParametersEditor({
  action,
  parameters,
  onChange,
}: ActionTestParametersEditorProps) {
  const entries = getParameterEntries(action, parameters);

  const handleValueChange = (entry: ParameterEntry, text: string) =>
    onChange(
      text === ""
        ? _.omit(parameters, entry.key)
        : { ...parameters, [entry.key]: parseParameterValue(entry, text) },
    );

  return (
    <DataTestSection
      label={t`Parameters`}
      description={t`The action runs with these values. Leave one empty to use its default. To add a parameter, add it to the action's query.`}
    >
      <Card withBorder px="lg" py="md">
        {entries.length > 0 ? (
          <Stack gap="md">
            {entries.map((entry) => (
              <TextInput
                key={entry.key}
                w={320}
                label={
                  entry.isOptional ? (
                    <>
                      {entry.name}{" "}
                      <Text
                        component="span"
                        c="text-secondary"
                        fz="sm"
                        lh="inherit"
                      >
                        {t`(optional)`}
                      </Text>
                    </>
                  ) : (
                    entry.name
                  )
                }
                placeholder={t`Default`}
                value={getCellText(parameters[entry.key] ?? null)}
                onChange={(event) =>
                  handleValueChange(entry, event.target.value)
                }
              />
            ))}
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
    isOptional:
      fieldSettings[parameter.id]?.required === false ||
      parameter.required === false,
  }));
  const unknownEntries = Object.keys(parameters)
    .filter((key) => !knownKeys.has(key))
    .map((key) => ({ key, name: key, isNumber: false, isOptional: true }));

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

function parseParameterValue(
  entry: ParameterEntry,
  text: string,
): ActionTestParameterValue {
  return (entry.isNumber ? parseNumberText(text) : undefined) ?? text;
}
