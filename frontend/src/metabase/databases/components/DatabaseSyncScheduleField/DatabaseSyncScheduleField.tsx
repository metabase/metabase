import { useField, useFormikContext } from "formik";
import type { ChangeEvent, JSX, ReactNode } from "react";
import { useCallback } from "react";
import { t } from "ttag";

import { Schedule } from "metabase/common/components/Schedule";
import type { ScheduleValue } from "metabase/common/components/Schedule/domain";
import type { ScheduleChangeEvent } from "metabase/common/components/Schedule/types";
import { Box, Switch } from "metabase/ui";
import type {
  DatabaseData,
  ScheduleSettings,
  ScheduleType,
} from "metabase-types/api";

import { getSharedSwitchProps } from "../styles";

const DEFAULT_SCHEDULE: ScheduleSettings = {
  schedule_day: "mon",
  schedule_frame: null,
  schedule_hour: 0,
  schedule_type: "daily",
};

const SCHEDULE_OPTIONS: ScheduleType[] = ["hourly", "daily"];

export interface DatabaseSyncScheduleFieldProps {
  name: string;
  title?: string;
  description?: ReactNode;
}

const DatabaseSyncScheduleField = ({
  name,
  title,
  description,
}: DatabaseSyncScheduleFieldProps): JSX.Element => {
  const [{ value }, , { setValue }] = useField<ScheduleValue | undefined>(name);
  const { values, setFieldValue } = useFormikContext<DatabaseData>();

  const isScheduledSyncEnabled =
    values.settings?.["database-enable-scheduled-sync"] ?? true;

  const handleToggleScheduledSync = useCallback(
    (event: ChangeEvent<HTMLInputElement>) => {
      void setFieldValue("settings", {
        ...values.settings,
        "database-enable-scheduled-sync": event.target.checked,
      });
    },
    [setFieldValue, values.settings],
  );

  const handleScheduleChange = useCallback(
    ({ value }: ScheduleChangeEvent) => void setValue(value),
    [setValue],
  );

  return (
    <Box mb="lg" data-testid="database-sync-schedule-field">
      <Switch
        checked={isScheduledSyncEnabled}
        onChange={handleToggleScheduledSync}
        label={title}
        description={description}
        {...getSharedSwitchProps()}
      />
      <Schedule
        mt="lg"
        disabled={!isScheduledSyncEnabled}
        value={value ?? DEFAULT_SCHEDULE}
        scheduleOptions={SCHEDULE_OPTIONS}
        verb={t`Sync`}
        minutesOnHourPicker
        onScheduleChange={handleScheduleChange}
      />
    </Box>
  );
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default DatabaseSyncScheduleField;
