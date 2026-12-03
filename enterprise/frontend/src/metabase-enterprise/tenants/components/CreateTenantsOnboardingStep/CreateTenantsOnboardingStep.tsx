import type { SetStateAction } from "react";
import { useCallback } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { useToast } from "metabase/common/hooks";
import { createEmptyTenantDraft } from "metabase/embedding/setup-guide/components/SetupPermissionsAndTenantsPage/utils";
import type {
  CreatedTenantData,
  TenantDraft,
} from "metabase/plugins/oss/tenants";
import {
  ActionIcon,
  Button,
  Flex,
  Group,
  Icon,
  Paper,
  Stack,
  TextInput,
} from "metabase/ui";
import { slugify } from "metabase/utils/formatting";
import { uuid } from "metabase/utils/uuid";
import type { DataSegregationStrategy, FieldId } from "metabase-types/api";

import { useCreateTenantMutation } from "../../../api/tenants";

import S from "./CreateTenantsOnboardingStep.module.css";
import { TenantIdentifierInput } from "./TenantIdentifierInput";
import { getIsolationFieldConfig } from "./isolation-field-config";

export const CreateTenantsOnboardingStep = ({
  onTenantsCreated,
  tenants,
  onTenantsChange,
  selectedFieldIds,
  strategy,
  rlsColumnName,
}: {
  onTenantsCreated?: (tenants: CreatedTenantData[]) => void;
  tenants: TenantDraft[];
  onTenantsChange: (value: SetStateAction<TenantDraft[]>) => void;
  selectedFieldIds?: FieldId[];
  strategy?: DataSegregationStrategy | null;
  rlsColumnName?: string | null;
}) => {
  const [sendToast] = useToast();

  const [createTenant, { isLoading }] = useCreateTenantMutation();

  const addTenantCard = useCallback(() => {
    const draftId = uuid();
    onTenantsChange((prev) => {
      const slugs = new Set(prev.map(({ slug }) => slug));
      let index = prev.length + 1;
      let draft = createEmptyTenantDraft(index, draftId);
      while (slugs.has(draft.slug)) {
        draft = createEmptyTenantDraft(++index, draftId);
      }
      return [...prev, draft];
    });
  }, [onTenantsChange]);

  const updateTenantCard = useCallback(
    (draftId: string, field: keyof CreatedTenantData, value: string) => {
      onTenantsChange((prev) =>
        prev.map((tenant) => {
          if (tenant.draftId !== draftId) {
            return tenant;
          }

          const updated = { ...tenant, [field]: value };

          // re-generate slug when name changes
          if (field === "name") {
            updated.slug = slugify(value).replaceAll("_", "-");
          }

          return updated;
        }),
      );
    },
    [onTenantsChange],
  );

  const removeTenantCard = useCallback(
    (draftId: string) => {
      onTenantsChange((prev) =>
        prev.filter((tenant) => tenant.draftId !== draftId),
      );
    },
    [onTenantsChange],
  );

  const fieldConfig = getIsolationFieldConfig(strategy);

  const handleCreateTenants = useCallback(async () => {
    try {
      // Create all tenants sequentially
      for (const tenant of tenants) {
        const attributes =
          fieldConfig && tenant.dataIsolationFieldValue
            ? { [fieldConfig.attributeKey]: tenant.dataIsolationFieldValue }
            : {};

        await createTenant({
          name: tenant.name,
          slug: tenant.slug,
          attributes,
        }).unwrap();
      }

      sendToast({
        icon: "check",
        toastColor: "feedback-positive",
        message: t`Tenants created successfully`,
      });

      // Pass the created tenants to the parent
      onTenantsCreated?.(
        tenants.map(({ name, slug, dataIsolationFieldValue }) => ({
          name,
          slug,
          dataIsolationFieldValue,
        })),
      );
    } catch (error) {
      sendToast({
        variant: "negative",
        message: getErrorMessage(error, t`Failed to create tenants`),
      });
    }
  }, [tenants, fieldConfig, createTenant, sendToast, onTenantsCreated]);

  const isValid = tenants.every(
    (tenant) =>
      tenant.name.trim() &&
      tenant.slug.trim() &&
      tenant.dataIsolationFieldValue.trim(),
  );

  return (
    <Stack gap="lg">
      <Stack gap="lg">
        {tenants.map((tenant) => (
          <Paper key={tenant.draftId} withBorder p="lg" radius="sm">
            <Stack gap="lg">
              <Group justify="space-between" align="center">
                <TextInput
                  value={tenant.name}
                  onChange={(e) =>
                    updateTenantCard(tenant.draftId, "name", e.target.value)
                  }
                  placeholder={t`Tenant name`}
                  flex={1}
                  fw="bold"
                  classNames={{ input: S.TenantNameInput }}
                />
                {tenants.length > 1 && (
                  <ActionIcon
                    variant="subtle"
                    size="sm"
                    onClick={() => removeTenantCard(tenant.draftId)}
                    aria-label={t`Remove tenant`}
                  >
                    <Icon name="close" />
                  </ActionIcon>
                )}
              </Group>

              <TextInput
                label={t`Tenant slug`}
                description={t`Can't be changed later. Used to reference tenants via API and SSO.`}
                value={tenant.slug}
                onChange={(e) =>
                  updateTenantCard(tenant.draftId, "slug", e.target.value)
                }
                placeholder="tenant-slug"
              />

              {strategy === "row-column-level-security" && (
                <TenantIdentifierInput
                  value={tenant.dataIsolationFieldValue}
                  onChange={(value) =>
                    updateTenantCard(
                      tenant.draftId,
                      "dataIsolationFieldValue",
                      value,
                    )
                  }
                  selectedFieldIds={selectedFieldIds}
                  columnName={rlsColumnName}
                />
              )}

              {(strategy === "connection-impersonation" ||
                strategy === "database-routing") &&
                fieldConfig && (
                  <TextInput
                    label={fieldConfig.label}
                    description={fieldConfig.description}
                    value={tenant.dataIsolationFieldValue}
                    onChange={(e) =>
                      updateTenantCard(
                        tenant.draftId,
                        "dataIsolationFieldValue",
                        e.target.value,
                      )
                    }
                    placeholder={fieldConfig.placeholder}
                  />
                )}
            </Stack>
          </Paper>
        ))}
      </Stack>

      <Flex justify="space-between" align="center">
        <Button
          variant="transparent"
          size="compact-md"
          leftSection={<Icon name="add" />}
          onClick={addTenantCard}
        >
          {t`New tenant`}
        </Button>

        <Button
          variant="filled"
          onClick={handleCreateTenants}
          loading={isLoading}
          disabled={!isValid}
        >
          {t`Create tenants`}
        </Button>
      </Flex>
    </Stack>
  );
};
