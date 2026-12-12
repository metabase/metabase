import { useField, useFormikContext } from "formik";
import { useId, useMemo } from "react";
import { t } from "ttag";
import * as Yup from "yup";

import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { useToast } from "metabase/common/hooks";
import {
  Form,
  FormErrorMessage,
  FormNumberInput,
  FormProvider,
  FormRadioGroup,
  FormSelect,
  FormSubmitButton,
  FormSwitch,
  FormTextInput,
} from "metabase/forms";
import {
  CollapsibleSettingsSection,
  SETTINGS_CARD_STACK_PROPS,
  SETTINGS_CARD_TITLE_PROPS,
  SettingsSection,
  SwitchSettingsSection,
} from "metabase/settings-components";
import { Divider, Group, Input, Radio, Stack, Text } from "metabase/ui";
import * as Errors from "metabase/utils/errors";

import { RunCleanupButton } from "./RunCleanupButton";
import type {
  CleanupRun,
  DataRetention,
  DataRetentionFormValues,
  DataRetentionSettings,
} from "./types";
import {
  getAdvancedDescription,
  getCleanupTimeOptions,
  getLastCleanupMessage,
  getRetentionPeriodOptions,
} from "./utils";

const VALIDATION_SCHEMA = Yup.object({
  cleanupEnabled: Yup.boolean(),
  reportEmail: Yup.string().when("cleanupEnabled", {
    is: true,
    then: (schema) => schema.email(Errors.email),
  }),
  cleanupBatchSize: Yup.number()
    .nullable()
    .required(Errors.required)
    .integer(Errors.positive)
    .positive(Errors.positive),
});

type DataRetentionFormProps = {
  dataRetention: DataRetention;
  onSave: (settings: DataRetentionSettings) => Promise<void>;
  onRunCleanup: () => Promise<CleanupRun>;
};

export function DataRetentionForm({
  dataRetention,
  onSave,
  onRunCleanup,
}: DataRetentionFormProps) {
  const [sendToast] = useToast();

  const handleSubmit = async ({
    cleanupBatchSize,
    ...values
  }: DataRetentionFormValues) => {
    // the schema rejects an empty batch size before the form submits
    if (cleanupBatchSize === null) {
      return;
    }
    await onSave({ ...values, cleanupBatchSize });
    sendToast({ message: t`Changes saved` });
  };

  return (
    <FormProvider<DataRetentionFormValues>
      initialValues={dataRetention.settings}
      validationSchema={VALIDATION_SCHEMA}
      enableReinitialize
      onSubmit={handleSubmit}
    >
      <DataRetentionFormBody
        dataRetention={dataRetention}
        onRunCleanup={onRunCleanup}
      />
    </FormProvider>
  );
}

type DataRetentionFormBodyProps = Pick<
  DataRetentionFormProps,
  "dataRetention" | "onRunCleanup"
>;

function DataRetentionFormBody({
  dataRetention,
  onRunCleanup,
}: DataRetentionFormBodyProps) {
  const { values, dirty, isSubmitting } =
    useFormikContext<DataRetentionFormValues>();

  return (
    <Form>
      <Stack gap="xl">
        <AutomaticCleanupSection />
        <SettingsSection
          title={t`How long to keep data`}
          titleProps={SETTINGS_CARD_TITLE_PROPS}
          stackProps={SETTINGS_CARD_STACK_PROPS}
        >
          <RetentionPeriodRadioGroup
            name="queryHistoryRetention"
            label={t`Query history`}
            description={t`Who ran which query, when, and how long it took.`}
          />
          <RetentionPeriodRadioGroup
            name="auditLogRetention"
            label={t`Audit logs`}
            description={t`Who viewed, changed, or downloaded what.`}
          />
          <Divider />
          <Group justify="space-between" wrap="nowrap" gap="lg">
            <Stack gap="xs">
              <Text fw="bold">{t`Run cleanup now`}</Text>
              <Text c="text-secondary" size="sm">
                {t`Delete everything older than the saved retention periods, without waiting for the next automatic cleanup.`}
              </Text>
              <Text c="text-secondary" size="sm">
                {getLastCleanupMessage(dataRetention.lastCleanup)}
              </Text>
            </Stack>
            <RunCleanupButton
              savedSettings={dataRetention.settings}
              hasUnsavedChanges={dirty}
              onRunCleanup={onRunCleanup}
            />
          </Group>
        </SettingsSection>
        <CollapsibleSettingsSection
          title={t`Advanced`}
          description={getAdvancedDescription(values)}
        >
          <Stack gap="xl">
            <FormNumberInput
              name="cleanupBatchSize"
              label={t`Rows per batch`}
              description={t`How many rows each delete removes. Smaller batches put less load on the application database, and take longer.`}
              nullable
              min={1}
              maw="16rem"
            />
            <PauseDuringBusinessHoursSwitch />
          </Stack>
        </CollapsibleSettingsSection>
        <FormErrorMessage />
        <Group justify="flex-end" gap="sm">
          <FormSubmitButton
            label={t`Save changes`}
            variant="filled"
            disabled={!dirty}
          />
        </Group>
      </Stack>
      <LeaveRouteConfirmModal isEnabled={dirty && !isSubmitting} />
    </Form>
  );
}

function AutomaticCleanupSection() {
  const [{ value: isEnabled }, , { setValue: setIsEnabled }] =
    useField<boolean>("cleanupEnabled");
  const cleanupTimeOptions = useMemo(() => getCleanupTimeOptions(), []);

  return (
    <SwitchSettingsSection
      title={t`Automatic cleanup`}
      description={t`Deletes query history and audit logs once a day, when they're older than their retention periods.`}
      checked={isEnabled}
      onChange={(checked) => void setIsEnabled(checked)}
    >
      <FormSelect
        name="cleanupTime"
        label={t`Cleanup time`}
        description={t`When the daily cleanup starts, in the report timezone.`}
        data={cleanupTimeOptions}
        maw="16rem"
      />
      <FormTextInput
        name="reportEmail"
        label={t`Weekly report email`}
        description={t`Gets a weekly summary of what was deleted. Leave it empty to skip the report.`}
        placeholder="admin@example.com"
      />
    </SwitchSettingsSection>
  );
}

type RetentionPeriodRadioGroupProps = {
  name: "queryHistoryRetention" | "auditLogRetention";
  label: string;
  description: string;
};

function RetentionPeriodRadioGroup({
  name,
  label,
  description,
}: RetentionPeriodRadioGroupProps) {
  return (
    <FormRadioGroup name={name} label={label} description={description}>
      <Stack gap="sm" mt="xxs">
        {getRetentionPeriodOptions().map((option) => (
          <Radio key={option.value} value={option.value} label={option.label} />
        ))}
      </Stack>
    </FormRadioGroup>
  );
}

function PauseDuringBusinessHoursSwitch() {
  const id = useId();
  const [{ value: isPaused }] = useField<boolean>("pauseDuringBusinessHours");

  return (
    <Input.Wrapper
      id={id}
      label={t`Pause during business hours`}
      description={t`Cleanup stops between 9 AM and 5 PM on weekdays, and picks up where it left off afterwards.`}
    >
      <FormSwitch
        id={id}
        name="pauseDuringBusinessHours"
        label={isPaused ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}
