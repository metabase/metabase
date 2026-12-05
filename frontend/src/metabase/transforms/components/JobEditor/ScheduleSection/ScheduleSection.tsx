import { useDisclosure } from "@mantine/hooks";
import { c, t } from "ttag";

import {
  useCancelJobRunMutation,
  useRunTransformJobMutation,
} from "metabase/api";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import {
  Schedule,
  cronToBuilderValue,
} from "metabase/common/components/Schedule";
import type {
  ScheduleBuilderValue,
  ScheduleValue,
  ScheduleValueType,
} from "metabase/common/components/Schedule/domain";
import { isScheduleCronValue } from "metabase/common/components/Schedule/domain";
import type { ScheduleChangeEvent } from "metabase/common/components/Schedule/types";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { useMetadataToasts } from "metabase/common/hooks";
import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { useSetting } from "metabase/settings";
import { Box, Divider, Group, Tooltip } from "metabase/ui";
import { getScheduleExplanation, useCronLibraries } from "metabase/utils/cron";
import { isResourceNotFoundError } from "metabase/utils/errors";
import type {
  RemoteSyncWorktree,
  ScheduleDisplayType,
} from "metabase-types/api";

import { trackTransformJobTriggerManualRun } from "../../../analytics";
import { RunButton } from "../../RunButton";
import { RunStatus } from "../../RunStatus";
import type { TransformJobInfo } from "../types";

type ScheduleSectionProps = {
  job: TransformJobInfo;
  readOnly?: boolean;
  onScheduleChange: (
    schedule: string,
    uiDisplayType: ScheduleDisplayType,
  ) => void;
};

export function ScheduleSection({
  job,
  readOnly,
  onScheduleChange,
}: ScheduleSectionProps) {
  return (
    <TitleSection
      label={t`Schedule`}
      description={t`Configure when this job should run.`}
    >
      <Box px="xxl" py="xl">
        <Box display="contents" component="fieldset" disabled={readOnly}>
          <ScheduleWidget job={job} onChangeSchedule={onScheduleChange} />
        </Box>
      </Box>
      <Divider />
      <Group px="xxl" py="lg" justify="space-between">
        <RunStatus
          run={job?.last_run ?? null}
          neverRunMessage={t`This job hasn’t been run before.`}
        />
        <RunButtonSection job={job} />
      </Group>
    </TitleSection>
  );
}

type ScheduleWidgetProps = {
  job: TransformJobInfo;
  onChangeSchedule: (
    schedule: string,
    uiDisplayType: ScheduleDisplayType,
  ) => void;
};

const SCHEDULE_OPTIONS: ScheduleValueType[] = [
  "hourly",
  "daily",
  "weekly",
  "monthly",
  "cron",
];

const DEFAULT_SETTINGS: ScheduleBuilderValue = {
  schedule_type: "hourly",
  schedule_minute: 0,
};

function ScheduleWidget({ job, onChangeSchedule }: ScheduleWidgetProps) {
  useCronLibraries();
  const verb = c("A verb in the imperative mood").t`Run`;
  const timezone = useSetting("report-timezone-long");

  const renderScheduleDescription = (
    value: ScheduleValue,
    cronString: string,
  ) => {
    if (!isScheduleCronValue(value)) {
      return null;
    }

    const scheduleExplanation = getScheduleExplanation(cronString);
    if (scheduleExplanation == null) {
      return null;
    }

    return t`This job will run ${scheduleExplanation}, ${timezone}`;
  };

  const value: ScheduleValue =
    job.ui_display_type === "cron/raw"
      ? { schedule_type: "cron", cron: job.schedule }
      : (cronToBuilderValue(job.schedule) ?? DEFAULT_SETTINGS);

  const handleChange = ({ value, cronString }: ScheduleChangeEvent) => {
    if (!cronString) {
      return;
    }
    onChangeSchedule(
      cronString,
      isScheduleCronValue(value) ? "cron/raw" : "cron/builder",
    );
  };

  return (
    <Schedule
      value={value}
      scheduleOptions={SCHEDULE_OPTIONS}
      verb={verb}
      timezone={timezone}
      layout="horizontal"
      renderScheduleDescription={renderScheduleDescription}
      data-testid="schedule-picker"
      onScheduleChange={handleChange}
    />
  );
}

type RunButtonSectionProps = {
  job: TransformJobInfo;
};

function RunButtonSection({ job }: RunButtonSectionProps) {
  const [runJob] = useRunTransformJobMutation();
  const [cancelJobRun] = useCancelJobRunMutation();
  const { sendErrorToast } = useMetadataToasts();
  const [
    isCancelModalOpen,
    { open: openCancelModal, close: closeCancelModal },
  ] = useDisclosure(false);
  const worktree = useSelector(PLUGIN_REMOTE_SYNC.getCurrentWorktree);
  const isSaved = job.id != null;
  const isRunDisabled = !isSaved || job.can_execute === false;
  const disabledReason = getRunDisabledReason({ job, worktree });

  const handleRun = async () => {
    if (job.id == null) {
      return;
    }

    trackTransformJobTriggerManualRun({ jobId: job.id });

    const { error } = await runJob(job.id);

    if (error) {
      sendErrorToast(t`Failed to run job`);
    }
  };

  const handleCancel = async () => {
    if (job.id == null || job.last_run?.id == null) {
      return;
    }
    const { error } = await cancelJobRun({
      jobId: job.id,
      runId: job.last_run.id,
    });
    if (error && !isResourceNotFoundError(error)) {
      sendErrorToast(t`Failed to cancel job`);
    }
  };

  return (
    <>
      <Tooltip
        label={disabledReason}
        disabled={!isRunDisabled || disabledReason == null}
      >
        <RunButton
          id={job.id}
          run={job.last_run}
          isDisabled={isRunDisabled}
          allowCancellation
          onRun={handleRun}
          onCancel={openCancelModal}
        />
      </Tooltip>
      <ConfirmModal
        title={t`Cancel this run?`}
        message={t`This stops the job run and requests cancellation of any transforms still in progress. Transforms that have already finished won't be reverted.`}
        confirmButtonText={t`Cancel run`}
        closeButtonText={t`Keep running`}
        opened={isCancelModalOpen}
        onClose={closeCancelModal}
        onConfirm={() => {
          void handleCancel();
          closeCancelModal();
        }}
      />
    </>
  );
}

type RunDisabledReasonOpts = {
  job: TransformJobInfo;
  worktree: RemoteSyncWorktree | null;
};

function getRunDisabledReason({ job, worktree }: RunDisabledReasonOpts) {
  if (worktree != null && !worktree.is_default) {
    return t`Transform jobs can't be run in a worktree.`;
  }
  if (job.tag_ids == null || job.tag_ids.length === 0) {
    return t`This job doesn't have tags to run.`;
  }
}
