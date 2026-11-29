import { useDisclosure } from "@mantine/hooks";
import type { ReactNode } from "react";
import { useEffect, useState } from "react";
import { t } from "ttag";

import { getErrorStatus } from "metabase/api/client/errors";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { useMetadataToasts } from "metabase/common/hooks";
import AttributesS from "metabase/data-studio/data-model/pages/DataModel/TableSection/TableAttributes.module.css";
import { MetadataRow } from "metabase/data-studio/data-model/pages/DataModel/TableSection/TableMetadata";
import { TableSectionGroup } from "metabase/data-studio/data-model/pages/DataModel/TableSection/TableSectionGroup";
import { LabeledValue, TitledSection } from "metabase/metadata/components";
import type { ConformanceGroupSettingsProps } from "metabase/plugins";
import { useNavigate } from "metabase/router";
import {
  Button,
  Checkbox,
  Divider,
  Group,
  NumberInput,
  Select,
  Stack,
  Text,
} from "metabase/ui";
import {
  useDeleteConformanceDeclarationMutation,
  useGetConformanceDeclarationQuery,
  useGetConformanceGroupQuery,
} from "metabase-enterprise/api";
import type {
  ConformanceCloseRule,
  ConformanceDeclaration,
  ConformanceGroupDetails,
  ConformanceOrderedParameter,
} from "metabase-types/api";

import {
  type DataModelPage,
  getDataModelUrl,
  useOpenDeclaration,
} from "../../hooks/use-open-declaration";
import { GroupingModal } from "../GroupingModal";

import { useCloseRule } from "./use-close-rule";
import {
  getCloseRuleModeOptions,
  getCloseRuleUnitLabel,
  getDefaultCloseRule,
  getGroupTitle,
  getSampleRow,
  getStandsForLabel,
  isCloseRuleMode,
  isPositiveInteger,
} from "./utils";

type Variant = ConformanceGroupSettingsProps["variant"];

/**
 * What the sample table of a group stands for; when its name pattern has an ordered parameter, which of its
 * partitions stay open; and for a group grouped by hand, the actions to edit or remove that grouping. Renders nothing
 * until the group has loaded.
 */
export function GroupSettings({
  groupId,
  variant,
}: ConformanceGroupSettingsProps) {
  const { data: group } = useGetConformanceGroupQuery(groupId);

  if (group == null) {
    return null;
  }

  const sampleRow = getSampleRow(group);
  const title = getGroupTitle(group);
  const Row = variant === "card" ? CardRow : SectionRow;
  const content = (
    <>
      <Row label={t`Name template`} value={group.name_template} />
      <Row label={t`Stands for`} value={getStandsForLabel(group)} />
      {sampleRow != null && (
        <Row label={sampleRow.label} value={sampleRow.value} />
      )}
      {group.ordered_parameter != null && (
        <>
          <Divider />
          <CloseRuleSettings
            group={group}
            orderedParameter={group.ordered_parameter}
            variant={variant}
          />
        </>
      )}
      {group.declaration_id != null && (
        <>
          <Divider />
          <DeclarationSettings
            group={group}
            declarationId={group.declaration_id}
            page={variant === "card" ? "data-studio" : "admin"}
          />
        </>
      )}
    </>
  );

  return (
    <div data-testid="group-settings">
      {variant === "card" ? (
        <TableSectionGroup title={title}>{content}</TableSectionGroup>
      ) : (
        <TitledSection title={title}>{content}</TitledSection>
      )}
    </div>
  );
}

type ContainerProps = {
  children: ReactNode;
};

type DeclarationSettingsProps = {
  group: ConformanceGroupDetails;
  declarationId: number;
  page: DataModelPage;
};

/** "Grouped by hand", with "Edit grouping" (the grouping form, `PUT`) and "Ungroup" (confirm, `DELETE`). */
function DeclarationSettings({
  group,
  declarationId,
  page,
}: DeclarationSettingsProps) {
  const { data: declaration } =
    useGetConformanceDeclarationQuery(declarationId);
  const [isEditOpen, { open: openEdit, close: closeEdit }] = useDisclosure();
  const [isUngroupOpen, { open: openUngroup, close: closeUngroup }] =
    useDisclosure();
  const [deleteDeclaration] = useDeleteConformanceDeclarationMutation();
  const { sendErrorToast, sendSuccessToast } = useMetadataToasts();
  const openDeclaration = useOpenDeclaration(page);
  const navigate = useNavigate();

  const handleSaved = async (savedDeclaration: ConformanceDeclaration) => {
    closeEdit();
    await openDeclaration(savedDeclaration);
  };

  const handleUngroup = async () => {
    if (declaration == null) {
      return;
    }
    const { error } = await deleteDeclaration(declaration.id);
    closeUngroup();
    if (error != null) {
      sendErrorToast(
        getErrorStatus(error) === 403
          ? t`You need permission to edit the metadata of all these tables to ungroup them.`
          : t`Failed to ungroup`,
      );
      return;
    }
    sendSuccessToast(t`Tables ungrouped`);
    navigate(
      getDataModelUrl(page, {
        databaseId: declaration.db_id,
        schemaName: group.canonical_schema ?? undefined,
        tableId: group.canonical_table_id ?? undefined,
      }),
    );
  };

  return (
    <Stack gap="sm" data-testid="declaration-settings">
      <Text c="text-secondary" size="sm">{t`Grouped by hand`}</Text>
      <Group gap="sm">
        <Button disabled={declaration == null} onClick={openEdit}>
          {t`Edit grouping`}
        </Button>
        <Button disabled={declaration == null} onClick={openUngroup}>
          {t`Ungroup`}
        </Button>
      </Group>

      {isEditOpen && declaration != null && (
        <GroupingModal
          databaseId={declaration.db_id}
          kind={declaration.kind}
          declaration={declaration}
          onSaved={handleSaved}
          onClose={closeEdit}
        />
      )}

      <ConfirmModal
        opened={isUngroupOpen}
        title={t`Ungroup these tables?`}
        message={t`Sync groups these tables on its own again.`}
        confirmButtonText={t`Ungroup`}
        onConfirm={handleUngroup}
        onClose={closeUngroup}
      />
    </Stack>
  );
}

type RowProps = {
  label: string;
  value: string;
};

function CardRow({ label, value }: RowProps) {
  return <MetadataRow label={label} value={value} />;
}

function SectionRow({ label, value }: RowProps) {
  return <LabeledValue label={label}>{value}</LabeledValue>;
}

type CloseRuleSettingsProps = {
  group: ConformanceGroupDetails;
  orderedParameter: ConformanceOrderedParameter;
  variant: Variant;
};

function CloseRuleSettings({
  group,
  orderedParameter,
  variant,
}: CloseRuleSettingsProps) {
  const { saveCloseRule, isSaving } = useCloseRule(group.id);
  const isClosing = group.close_rule != null;
  const rule = group.close_rule ?? getDefaultCloseRule(orderedParameter);
  const isDisabled = !isClosing || isSaving;

  const handleClosingChange = (checked: boolean) => {
    saveCloseRule(checked ? getDefaultCloseRule(orderedParameter) : null);
  };

  const handleModeChange = (mode: string | null) => {
    if (isCloseRuleMode(mode) && mode !== rule.mode) {
      saveCloseRule({ ...rule, mode });
    }
  };

  const handleValueChange = (value: number) => {
    if (value !== rule.value) {
      saveCloseRule({ ...rule, value });
    }
  };

  const ControlsContainer =
    variant === "card" ? CardControlsContainer : SectionControlsContainer;
  const controlProps =
    variant === "card"
      ? {
          className: AttributesS.gridLabelInput,
          classNames: { input: AttributesS.input, label: AttributesS.label },
        }
      : {};

  return (
    <Stack gap="md">
      <Stack gap="xs">
        <Checkbox
          label={t`Close partitions?`}
          checked={isClosing}
          disabled={isSaving}
          onChange={(event) => handleClosingChange(event.target.checked)}
        />
        <Text c="text-secondary" size="sm">
          {t`A closed partition is full. Sync does not read it again.`}
        </Text>
      </Stack>

      <ControlsContainer>
        <Select
          label={t`Keep open`}
          data={getCloseRuleModeOptions(orderedParameter)}
          value={rule.mode}
          disabled={isDisabled}
          onChange={handleModeChange}
          {...controlProps}
        />
        <CloseRuleValueInput
          rule={rule}
          label={getCloseRuleUnitLabel(rule.mode, orderedParameter)}
          disabled={isDisabled}
          onChange={handleValueChange}
          {...controlProps}
        />
      </ControlsContainer>

      <Text c="text-secondary" size="sm">
        {t`Takes effect at the next sync.`}
      </Text>
    </Stack>
  );
}

/** Label and control on one line, as in the Attributes card. */
function CardControlsContainer({ children }: ContainerProps) {
  return <div className={AttributesS.container}>{children}</div>;
}

function SectionControlsContainer({ children }: ContainerProps) {
  return <Stack gap="md">{children}</Stack>;
}

type CloseRuleValueInputProps = {
  rule: ConformanceCloseRule;
  label: string;
  disabled: boolean;
  className?: string;
  classNames?: { input: string; label: string };
  onChange: (value: number) => void;
};

/** Takes a positive integer and reports it on blur; any other input goes back to the saved value. */
function CloseRuleValueInput({
  rule,
  label,
  disabled,
  className,
  classNames,
  onChange,
}: CloseRuleValueInputProps) {
  const [inputValue, setInputValue] = useState<number | string>(rule.value);

  useEffect(() => {
    setInputValue(rule.value);
  }, [rule.value]);

  const handleBlur = () => {
    if (isPositiveInteger(inputValue)) {
      onChange(inputValue);
    } else {
      setInputValue(rule.value);
    }
  };

  return (
    <NumberInput
      label={label}
      value={inputValue}
      min={1}
      allowDecimal={false}
      allowNegative={false}
      disabled={disabled}
      className={className}
      classNames={classNames}
      onChange={setInputValue}
      onBlur={handleBlur}
    />
  );
}
