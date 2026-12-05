import { useState } from "react";
import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Button, Checkbox, Code, Group, List, Stack, Text } from "metabase/ui";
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
import type { HttpActionFormResolution } from "../HttpActionForm";
import { getSetNames } from "../HttpRequestValueTable";

import { hasFieldErrors } from "./ResolvedRequestSection";

type TemplateActionDetachSectionProps = {
  action: HttpProviderAction;
  resolution: HttpActionFormResolution;
  isDirty: boolean;
};

/** Offers to turn the saved, unchanged action into an HTTP request with the request it resolves to. */
export function TemplateActionDetachSection({
  action,
  resolution,
  isDirty,
}: TemplateActionDetachSectionProps) {
  const [detaching, setDetaching] = useState<ResolvedHttpAction>();
  const blocker = getDetachBlocker(isDirty, resolution);

  return (
    <TitleSection
      label={t`Detach`}
      withCard={false}
      description={t`Turn the action into an HTTP request with the resolved request, to edit all of it. It no longer gets fixes to the template.`}
    >
      <Group gap="md">
        <Button
          disabled={blocker !== undefined}
          onClick={() => setDetaching(resolution.resolved)}
        >
          {t`Detach to HTTP request`}
        </Button>
        {blocker !== undefined && <Text c="text-secondary">{blocker}</Text>}
      </Group>
      {detaching !== undefined && (
        <TemplateActionDetachModal
          action={action}
          resolved={detaching}
          onClose={() => setDetaching(undefined)}
        />
      )}
    </TitleSection>
  );
}

/** Why the action can't be detached yet; undefined when it can. */
function getDetachBlocker(
  isDirty: boolean,
  { isCurrent, error, blocker }: HttpActionFormResolution,
): string | undefined {
  if (isDirty) {
    return t`Save or discard your changes to detach.`;
  }
  if (blocker !== undefined) {
    return blocker;
  }
  if (error !== undefined) {
    return hasFieldErrors(error)
      ? t`Fix what's marked to detach.`
      : t`The request couldn't be resolved, so the action can't be detached.`;
  }
  return isCurrent ? undefined : t`Wait for the request to resolve.`;
}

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
function TemplateActionDetachModal({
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
