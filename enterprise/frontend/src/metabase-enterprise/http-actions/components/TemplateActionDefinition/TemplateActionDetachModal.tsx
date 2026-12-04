import { useState } from "react";
import { t } from "ttag";

import { Checkbox, Code, Group, List, Stack, Text } from "metabase/ui";
import {
  useCreateHttpRequestEnvMutation,
  useListHttpRequestEnvsQuery,
  useUpdateHttpActionMutation,
} from "metabase-enterprise/api";
import type {
  HttpProviderAction,
  ResolvedHttpAction,
} from "metabase-types/api";

import { ChangeConfirmModal } from "../ChangeConfirmModal";
import { getSetNames } from "../HttpRequestValueTable";

type TemplateActionDetachModalProps = {
  action: HttpProviderAction;
  resolved: ResolvedHttpAction;
  onClose: () => void;
};

/**
 * Turns the template action `action` into an HTTP request with `resolved`, what it resolves to. An HTTP request has no
 * defaults, so a variable whose default the template gives and this instance hasn't set is listed, and can be created
 * with that default.
 */
export function TemplateActionDetachModal({
  action,
  resolved,
  onClose,
}: TemplateActionDetachModalProps) {
  const { data: envs } = useListHttpRequestEnvsQuery();
  const [createEnv] = useCreateHttpRequestEnvMutation();
  const [updateHttpAction] = useUpdateHttpActionMutation();
  const [shouldCreateEnvs, setShouldCreateEnvs] = useState(true);
  const setEnvNames = getSetNames(envs);
  const unsetDefaults = Object.entries(resolved.env_defaults).filter(
    ([name]) => !setEnvNames?.has(name),
  );

  const detach = async () => {
    if (shouldCreateEnvs) {
      await Promise.all(
        unsetDefaults.map(([name, value]) =>
          createEnv({ name, value }).unwrap(),
        ),
      );
    }
    await updateHttpAction({
      id: action.id,
      type: "http_action",
      http_action: resolved.http_action,
      http_action_provider: null,
    }).unwrap();
  };

  return (
    <ChangeConfirmModal
      title={t`Detach ${action.name} from its template?`}
      content={
        unsetDefaults.length > 0 ? (
          <Stack gap="sm">
            <Text>{t`This instance hasn't set these variables, so the template's defaults apply. An HTTP request has no defaults:`}</Text>
            <List>
              {unsetDefaults.map(([name, value]) => (
                <List.Item key={name}>
                  <Group gap="sm">
                    <Code>{name}</Code>
                    <Text>{value}</Text>
                  </Group>
                </List.Item>
              ))}
            </List>
            <Checkbox
              label={t`Create them with these values`}
              checked={shouldCreateEnvs}
              onChange={(event) =>
                setShouldCreateEnvs(event.currentTarget.checked)
              }
            />
          </Stack>
        ) : undefined
      }
      message={t`It becomes an HTTP request with the resolved request, which you can edit in full. It no longer gets fixes to the template.`}
      confirmButtonText={t`Detach`}
      confirmButtonProps={{ disabled: envs === undefined }}
      successMessage={t`${action.name} detached from its template`}
      onConfirm={detach}
      onClose={onClose}
    />
  );
}
