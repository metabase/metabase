import { useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Button, Group, Stack, Text } from "metabase/ui";
import { useListHttpRequestSecretsQuery } from "metabase-enterprise/api";
import type {
  ActionProviderSecretSlot,
  HttpActionProviderDefinition,
} from "metabase-types/api";

import {
  type HttpActionErrors,
  getErrorMessages,
} from "../../hooks/use-http-action-draft";
import {
  SECRETS_KEY,
  getBoundName,
} from "../../hooks/use-http-provider-action-draft";
import { HttpActionErrorList } from "../HttpActionErrorList";
import { HttpRequestSecretModal } from "../HttpRequestSecretModal";
import { HttpRequestValueStatusBadge } from "../HttpRequestValueTable";

import { TemplateBindingSelect } from "./TemplateBindingSelect";
type TemplateSecretBindingsProps = {
  slots: ActionProviderSecretSlot[];
  definition: HttpActionProviderDefinition;
  errors: HttpActionErrors;
  readOnly: boolean;
  /** Binds `slot` to the secret named `name`. */
  onChange: (slot: string, name: string) => void;
};

export function TemplateSecretBindings({
  slots,
  definition,
  errors,
  readOnly,
  onChange,
}: TemplateSecretBindingsProps) {
  const { data: secrets } = useListHttpRequestSecretsQuery();
  const [creatingSlot, setCreatingSlot] = useState<ActionProviderSecretSlot>();
  const secretNames = (secrets ?? []).map(({ name }) => name);
  const slotKeys = slots.map(({ slot }) => getSlotKey(slot));

  return (
    <TitleSection
      label={t`Secret bindings`}
      withCard={false}
      asRegion
      description={t`The secret each slot of the template sends. Its value is set on this instance, on the Secrets tab.`}
    >
      {slots.length > 0 ? (
        <Stack gap="md">
          {slots.map((slot) => {
            const name = getBoundName(definition, "secrets", slot.slot);
            const secret = secrets?.find((other) => other.name === name);
            const isSet =
              secrets !== undefined ? secret?.set === true : undefined;
            return (
              <Group key={slot.slot} gap="sm" align="flex-end" wrap="nowrap">
                <TemplateBindingSelect
                  slot={slot.slot}
                  label={slot.name}
                  description={slot.description}
                  names={secretNames}
                  value={name}
                  error={errors[getSlotKey(slot.slot)]}
                  disabled={readOnly}
                  onChange={(next) => onChange(slot.slot, next)}
                />
                {isSet !== undefined && (
                  <HttpRequestValueStatusBadge isSet={isSet} mb="sm" />
                )}
                {!readOnly && isSet === false && (
                  <Button onClick={() => setCreatingSlot(slot)}>
                    {t`Create secret`}
                  </Button>
                )}
              </Group>
            );
          })}
        </Stack>
      ) : (
        <Text c="text-secondary">{t`The template sends no secrets.`}</Text>
      )}
      <HttpActionErrorList
        messages={getErrorMessages(
          _.omit(errors, (_message, key) => slotKeys.includes(key)),
          SECRETS_KEY,
        )}
      />
      {creatingSlot !== undefined && (
        <HttpRequestSecretModal
          initialName={getBoundName(definition, "secrets", creatingSlot.slot)}
          initialAllowedHosts={creatingSlot.allowed_hosts}
          onCreate={(secret) => onChange(creatingSlot.slot, secret.name)}
          onClose={() => setCreatingSlot(undefined)}
        />
      )}
    </TitleSection>
  );
}

function getSlotKey(slot: string) {
  return `${SECRETS_KEY}.${slot}`;
}
