import { useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Button, Group, Stack, Text } from "metabase/ui";
import { useListHttpRequestEnvsQuery } from "metabase-enterprise/api";
import type {
  ActionProviderEnvSlot,
  HttpActionProviderDefinition,
  HttpRequestEnv,
} from "metabase-types/api";

import {
  type HttpActionErrors,
  getErrorMessages,
} from "../../hooks/use-http-action-draft";
import {
  ENV_KEY,
  getBoundName,
} from "../../hooks/use-http-provider-action-draft";
import { HttpActionErrorList } from "../HttpActionErrorList";

import { TemplateBindingSelect } from "./TemplateBindingSelect";
import { getEnvValueInUse } from "./utils";

type TemplateEnvBindingsProps = {
  slots: ActionProviderEnvSlot[];
  definition: HttpActionProviderDefinition;
  errors: HttpActionErrors;
  readOnly: boolean;
  /** Binds `slot` to the variable named `name`. */
  onChange: (slot: string, name: string) => void;
};

export function TemplateEnvBindings({
  slots,
  definition,
  errors,
  readOnly,
  onChange,
}: TemplateEnvBindingsProps) {
  const { data: envs } = useListHttpRequestEnvsQuery();
  const slotKeys = slots.map(({ slot }) => getSlotKey(slot));

  return (
    <TitleSection
      label={t`Variable bindings`}
      withCard={false}
      asRegion
      description={t`The variable each slot of the template reads, such as its API root. Its value is set on this instance, on the Variables tab.`}
    >
      {slots.length > 0 ? (
        <Stack gap="md">
          {slots.map((slot) => (
            <TemplateEnvBinding
              key={slot.slot}
              slot={slot}
              name={getBoundName(definition, "env", slot.slot)}
              envs={envs}
              error={errors[getSlotKey(slot.slot)]}
              readOnly={readOnly}
              onChange={(name) => onChange(slot.slot, name)}
            />
          ))}
        </Stack>
      ) : (
        <Text c="text-secondary">{t`The template reads no variables.`}</Text>
      )}
      <HttpActionErrorList
        messages={getErrorMessages(
          _.omit(errors, (_message, key) => slotKeys.includes(key)),
          ENV_KEY,
        )}
      />
    </TitleSection>
  );
}

function getSlotKey(slot: string) {
  return `${ENV_KEY}.${slot}`;
}

type TemplateEnvBindingProps = {
  slot: ActionProviderEnvSlot;
  /** The variable the slot is bound to. */
  name: string;
  envs: HttpRequestEnv[] | undefined;
  error: string | undefined;
  readOnly: boolean;
  onChange: (name: string) => void;
};

/**
 * A slot shows the value it reads. Another variable is only for an instance that talks to two hosts, so its choice is
 * hidden until it's asked for.
 */
function TemplateEnvBinding({
  slot,
  name,
  envs,
  error,
  readOnly,
  onChange,
}: TemplateEnvBindingProps) {
  const [isExpanded, setIsExpanded] = useState(false);
  const valueInUse = getEnvValueInUse(slot, name, envs);

  return (
    <Stack gap="xs">
      {isExpanded ? (
        <Group gap="sm" align="flex-end" wrap="nowrap">
          <TemplateBindingSelect
            slot={slot.slot}
            label={slot.name}
            description={slot.description}
            names={(envs ?? []).map((env) => env.name)}
            value={name}
            error={error}
            disabled={readOnly}
            onChange={onChange}
          />
          <Button variant="subtle" onClick={() => setIsExpanded(false)}>
            {t`Done`}
          </Button>
        </Group>
      ) : (
        <Group gap="md" justify="space-between" wrap="nowrap">
          <Stack gap="xs">
            <Text fw="bold">{slot.name}</Text>
            <Text c="text-secondary">{slot.description}</Text>
          </Stack>
          {!readOnly && (
            <Button variant="subtle" onClick={() => setIsExpanded(true)}>
              {t`Use another variable`}
            </Button>
          )}
        </Group>
      )}
      <Group gap="sm">
        <Text ff="monospace">{name}</Text>
        {valueInUse !== undefined && <Text>{valueInUse}</Text>}
      </Group>
      {!isExpanded && (
        <HttpActionErrorList messages={error !== undefined ? [error] : []} />
      )}
    </Stack>
  );
}
