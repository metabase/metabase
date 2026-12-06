import { type ReactNode, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { Button, Group, Select, Stack, Text } from "metabase/ui";
import {
  useListHttpRequestEnvsQuery,
  useListHttpRequestSecretsQuery,
} from "metabase-enterprise/api";
import type {
  ActionProvider,
  ActionProviderEnvSlot,
  ActionProviderSecretSlot,
  HttpRequestEnv,
} from "metabase-types/api";

import { SHORT_INPUT_WIDTH, getUrlWithoutScheme } from "../../utils";
import { ErrorList, FormSection, useHttpActionField } from "../HttpActionForm";
import { HttpRequestSecretModal } from "../HttpRequestSecretModal";
import { HttpRequestValueStatusBadge } from "../HttpRequestValueTable";

import { DEFINITION_KEY } from "./utils";

type BindingKind = "secrets" | "env";

/** The secret and variable slots of `provider`, each bound to a name of this instance. */
export function TemplateBindings({ provider }: { provider: ActionProvider }) {
  const { secrets: secretSlots = [], env: envSlots = [] } = provider;
  return (
    <>
      <TemplateListSection
        label={t`Secret bindings`}
        description={t`The secret each slot of the template sends. Its value is set on this instance, on the Secrets tab.`}
        emptyText={t`The template sends no secrets.`}
        prefix={`${DEFINITION_KEY}.secrets`}
        slugs={secretSlots.map(({ slot }) => slot)}
      >
        {secretSlots.map((slot) => (
          <SecretBinding key={slot.slot} slot={slot} />
        ))}
      </TemplateListSection>
      <TemplateListSection
        label={t`Variable bindings`}
        description={t`The variable each slot of the template reads, such as its API root. Its value is set on this instance, on the Variables tab.`}
        emptyText={t`The template reads no variables.`}
        prefix={`${DEFINITION_KEY}.env`}
        slugs={envSlots.map(({ slot }) => slot)}
      >
        {envSlots.map((slot) => (
          <EnvBinding key={slot.slot} slot={slot} />
        ))}
      </TemplateListSection>
    </>
  );
}

type TemplateListSectionProps = {
  label: string;
  description: string;
  emptyText: string;
  /** Where the section's errors are. */
  prefix: string;
  /** The items' keys under `prefix`: a slot's name, or an entry's or a parameter's slug. */
  slugs: string[];
  /** Whether an item shows the errors under its key, and not only the one at it. */
  showsNestedErrors?: boolean;
  children: ReactNode;
};

/** A section of a template's items, or `emptyText` while it has none, followed by the errors no item shows. */
export function TemplateListSection({
  emptyText,
  prefix,
  slugs,
  showsNestedErrors = false,
  children,
  ...sectionProps
}: TemplateListSectionProps) {
  const itemKeys = slugs.map((slug) => `${prefix}.${slug}`);
  return (
    <FormSection {...sectionProps}>
      {slugs.length > 0 ? (
        <Stack gap="md">{children}</Stack>
      ) : (
        <Text c="text-secondary">{emptyText}</Text>
      )}
      <ErrorList
        prefix={prefix}
        fieldKeys={showsNestedErrors ? [] : itemKeys}
        except={showsNestedErrors ? itemKeys : []}
      />
    </FormSection>
  );
}

function SecretBinding({ slot }: { slot: ActionProviderSecretSlot }) {
  const { data: secrets } = useListHttpRequestSecretsQuery();
  const binding = useBinding("secrets", slot);
  const [isCreating, setIsCreating] = useState(false);
  // undefined while the secrets load
  const isSet = secrets?.some(({ name, set }) => name === binding.name && set);

  return (
    <Group gap="sm" align="flex-end" wrap="nowrap">
      <BindingSelect binding={binding} values={secrets} />
      {isSet !== undefined && (
        <HttpRequestValueStatusBadge isSet={isSet} mb="sm" />
      )}
      {!binding.readOnly && isSet === false && (
        <Button onClick={() => setIsCreating(true)}>{t`Create secret`}</Button>
      )}
      {isCreating && (
        <HttpRequestSecretModal
          initialName={binding.name}
          initialAllowedHosts={slot.allowed_hosts}
          onCreate={(secret) => binding.bind(secret.name)}
          onClose={() => setIsCreating(false)}
        />
      )}
    </Group>
  );
}

/**
 * A slot shows the value it reads. Another variable is only for an instance that talks to two hosts, so its choice is
 * hidden until it's asked for.
 */
function EnvBinding({ slot }: { slot: ActionProviderEnvSlot }) {
  const { data: envs } = useListHttpRequestEnvsQuery();
  const binding = useBinding("env", slot);
  const [isExpanded, setIsExpanded] = useState(false);
  const valueInUse = getEnvValueInUse(slot, binding.name, envs);

  return (
    <Stack gap="xs">
      {isExpanded ? (
        <Group gap="sm" align="flex-end" wrap="nowrap">
          <BindingSelect binding={binding} values={envs} />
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
          {!binding.readOnly && (
            <Button variant="subtle" onClick={() => setIsExpanded(true)}>
              {t`Use another variable`}
            </Button>
          )}
        </Group>
      )}
      <Group gap="sm">
        <Text ff="monospace">{binding.name}</Text>
        {valueInUse !== undefined && <Text>{valueInUse}</Text>}
      </Group>
      {!isExpanded && binding.error !== undefined && (
        <ErrorList messages={[binding.error]} />
      )}
    </Stack>
  );
}

type Binding = ReturnType<typeof useBinding>;

/** The name `slot` reads, its own while the action binds it to none. */
function useBinding(
  kind: BindingKind,
  slot: { slot: string; name: string; description: string },
) {
  const { value, setValue, error, readOnly } = useHttpActionField<string>(
    `${DEFINITION_KEY}.${kind}.${slot.slot}`,
    { keepBlank: true },
  );
  return {
    slot,
    name: value ?? slot.slot,
    error,
    readOnly,
    // a slot that reads its own name needs no binding
    bind: (name: string) => setValue(name === slot.slot ? undefined : name),
  };
}

/** Picks what a slot reads among this instance's secrets or variables, `values`, and the slot's own name. */
function BindingSelect({
  binding: { slot, name, error, readOnly, bind },
  values = [],
}: {
  binding: Binding;
  values: { name: string }[] | undefined;
}) {
  return (
    <Select
      label={slot.name}
      description={slot.description}
      w={SHORT_INPUT_WIDTH}
      data={_.uniq([slot.slot, name, ...values.map((value) => value.name)])}
      value={name}
      error={error}
      disabled={readOnly}
      allowDeselect={false}
      searchable
      onChange={(next) => next !== null && bind(next)}
    />
  );
}

/**
 * The value an env slot reads from `name`, without its scheme, as an API root reads most clearly: the one this
 * instance has set, else the slot's default, which applies whatever the binding, else "Not set". Undefined while the
 * variables load.
 */
function getEnvValueInUse(
  slot: ActionProviderEnvSlot,
  name: string,
  envs: HttpRequestEnv[] | undefined,
): string | undefined {
  if (envs === undefined) {
    return undefined;
  }
  const env = envs.find((other) => other.name === name);
  if (env?.set) {
    return getUrlWithoutScheme(env.value);
  }
  return slot.default !== undefined
    ? t`${getUrlWithoutScheme(slot.default)} (default)`
    : t`Not set`;
}
