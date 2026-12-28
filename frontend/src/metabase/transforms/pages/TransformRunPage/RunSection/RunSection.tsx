import { useDisclosure } from "@mantine/hooks";
import { useCallback, useEffect, useState } from "react";
import { usePrevious } from "react-use";
import { t } from "ttag";

import {
  Api,
  skipToken,
  useCancelCurrentTransformRunMutation,
  useGetDatabaseQuery,
  useListDagRunTransformRunsQuery,
  useListTransformJobsQuery,
  useRunTransformDagMutation,
  useRunTransformMutation,
  useUpdateTransformMutation,
} from "metabase/api";
import { invalidateRemoteSyncContentTags } from "metabase/api/tags";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { Link } from "metabase/common/components/Link";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { useMetadataToasts } from "metabase/common/hooks";
import { getIsDefaultWorktree } from "metabase/common/remote-sync/selectors";
import { hasFeature } from "metabase/databases";
import { useDispatch, useSelector } from "metabase/redux";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import { isActiveRunStatus } from "metabase/transforms/utils";
import {
  Anchor,
  Box,
  Card,
  Divider,
  Group,
  Icon,
  Menu,
  Stack,
  Text,
  Tooltip,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { isResourceNotFoundError } from "metabase/utils/errors";
import type {
  Transform,
  TransformDagDirection,
  TransformDagRunId,
  TransformTagId,
} from "metabase-types/api";

import {
  trackTransformRunTagsUpdated,
  trackTransformTriggerDagRun,
  trackTransformTriggerManualRun,
} from "../../../analytics";
import { RunButton } from "../../../components/RunButton";
import { RunStatus } from "../../../components/RunStatus";
import { TagMultiSelect } from "../../../components/TagMultiSelect";

import { LogOutput } from "./LogOutput";
import { RunDagConfirmModal } from "./RunDagConfirmModal";

type RunSectionProps = {
  transform: Transform;
  readOnly?: boolean;
  noTitle?: boolean;
};

/**
 * The first run of a transform in a worktree replaces the ids of its target table in all content of the worktree.
 */
function useRefreshWorktreeContent() {
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);
  const dispatch = useDispatch();

  return useCallback(() => {
    if (!isDefaultWorktree) {
      dispatch(Api.util.invalidateTags(invalidateRemoteSyncContentTags()));
    }
  }, [isDefaultWorktree, dispatch]);
}

function useScheduledDagRun(transform: Transform) {
  const refreshWorktreeContent = useRefreshWorktreeContent();
  const [scheduledDagRunId, setScheduledDagRunId] =
    useState<TransformDagRunId | null>(null);

  const { data: members, error } = useListDagRunTransformRunsQuery(
    scheduledDagRunId != null ? { dagRunId: scheduledDagRunId } : skipToken,
    {
      pollingInterval: scheduledDagRunId != null ? POLLING_INTERVAL : undefined,
    },
  );

  const dagFinished =
    members != null &&
    members.length > 0 &&
    !members.some((run) => isActiveRunStatus(run.status));

  const dagUnavailable = error != null;

  useEffect(() => {
    if (scheduledDagRunId != null && (dagFinished || dagUnavailable)) {
      setScheduledDagRunId(null);
      refreshWorktreeContent();
    }
  }, [scheduledDagRunId, dagFinished, dagUnavailable, refreshWorktreeContent]);

  const hasRunThisCycle = members?.some(
    (run) => run.transform_id === transform.id,
  );

  const schedule = useCallback(
    (dagRunId: TransformDagRunId) => setScheduledDagRunId(dagRunId),
    [],
  );

  return {
    isScheduled:
      scheduledDagRunId != null &&
      !dagFinished &&
      !dagUnavailable &&
      !hasRunThisCycle,
    schedule,
  };
}

export function RunSection({ transform, readOnly, noTitle }: RunSectionProps) {
  const { isScheduled, schedule } = useScheduledDagRun(transform);

  const content = (
    <>
      <Stack>
        <Group p="xl" justify="space-between">
          <RunStatusSection transform={transform} isScheduled={isScheduled} />
          <RunButtonSection transform={transform} onScheduled={schedule} />
        </Group>
        <RunOutputSection transform={transform} />
      </Stack>
      <Divider />
      <Group p="xl" gap="xl">
        <Stack gap="sm">
          <Box fw="bold">{t`Run it on a schedule with tags`}</Box>
          <Box>{t`Jobs will run all transforms with their tags.`}</Box>
        </Stack>
        <TagSection transform={transform} readOnly={readOnly} />
      </Group>
    </>
  );

  if (noTitle) {
    return (
      <Card p={0} shadow="none" withBorder>
        {content}
      </Card>
    );
  }

  return (
    <TitleSection
      label={t`Run this transform`}
      description={t`This transform will be run whenever the jobs it belongs to are scheduled.`}
    >
      {content}
    </TitleSection>
  );
}

type RunStatusSectionProps = {
  transform: Transform;
  isScheduled: boolean;
};

function RunStatusSection({ transform, isScheduled }: RunStatusSectionProps) {
  const { id, last_run } = transform;

  const status = last_run?.status;
  const previousStatus = usePrevious(status);

  const runExtra = status === "succeeded" && previousStatus === "canceling" && (
    <Box
      c="text-secondary"
      ml="xl"
    >{t`This run succeeded before it had a chance to cancel.`}</Box>
  );

  if (isScheduled) {
    return (
      <Group gap="sm" data-testid="run-status">
        <Icon c="text-secondary" name="clock" />
        <Box>{t`Scheduled to run as part of a reprocess run.`}</Box>
      </Group>
    );
  }

  return (
    <Stack gap={0}>
      <RunStatus
        run={last_run ?? null}
        neverRunMessage={t`This transform hasn't been run before.`}
        runInfo={
          <Anchor
            key="link"
            component={Link}
            to={Urls.transformRunList({ transformIds: [id] })}
            lh="inherit"
          >
            {t`See all runs`}
          </Anchor>
        }
      />
      {runExtra}
    </Stack>
  );
}

type RunButtonSectionProps = {
  transform: Transform;
  onScheduled: (dagRunId: TransformDagRunId) => void;
};

function RunButtonSection({ transform, onScheduled }: RunButtonSectionProps) {
  const [runTransform] = useRunTransformMutation();
  const [runTransformDag, { isLoading: isSubmittingDag }] =
    useRunTransformDagMutation();
  const [cancelTransform] = useCancelCurrentTransformRunMutation();
  const { sendErrorToast, sendSuccessToast } = useMetadataToasts();
  const [
    isConfirmCancellationModalOpen,
    { close: closeConfirmModal, open: openConfirmModal },
  ] = useDisclosure(false);
  const [dagDirection, setDagDirection] =
    useState<TransformDagDirection | null>(null);
  const refreshWorktreeContent = useRefreshWorktreeContent();
  const isRunDisabled = transform.can_run === false;
  const disabledReason = useRunDisabledReason(transform);

  const handleRun = async () => {
    trackTransformTriggerManualRun({ transformId: transform.id });
    const { error } = await runTransform(transform.id);
    if (error) {
      sendErrorToast(t`Failed to run transform`);
      return;
    }
    refreshWorktreeContent();
  };

  const handleRunDag = async () => {
    const direction = dagDirection;
    if (direction == null) {
      return;
    }
    trackTransformTriggerDagRun({ transformId: transform.id, direction });
    const { data, error } = await runTransformDag({
      id: transform.id,
      direction,
    });
    setDagDirection(null);
    if (error) {
      sendErrorToast(t`Failed to run transforms`);
      return;
    }
    if (data?.dag_run_id != null) {
      onScheduled(data.dag_run_id);
    } else {
      sendSuccessToast(
        t`A reprocess run for this transform is already in progress.`,
      );
    }
  };

  const handleCancel = async () => {
    const { error } = await cancelTransform(transform.id);
    if (error && !isResourceNotFoundError(error)) {
      sendErrorToast(t`Failed to cancel transform`);
    }
  };

  return (
    <>
      <Tooltip
        label={disabledReason}
        disabled={!isRunDisabled || disabledReason == null}
      >
        <RunButton
          id={transform.id}
          run={transform.last_run}
          allowCancellation
          onRun={handleRun}
          onCancel={openConfirmModal}
          isDisabled={isRunDisabled}
          menuItems={
            isRunDisabled ? undefined : (
              <>
                <Menu.Item onClick={() => setDagDirection("upstream")}>
                  {t`Run this and all upstream transforms`}
                </Menu.Item>
                <Menu.Item onClick={() => setDagDirection("downstream")}>
                  {t`Run this and all downstream transforms`}
                </Menu.Item>
              </>
            )
          }
        />
      </Tooltip>
      <RunDagConfirmModal
        transformId={transform.id}
        direction={dagDirection}
        isConfirming={isSubmittingDag}
        onClose={() => setDagDirection(null)}
        onConfirm={handleRunDag}
      />
      <ConfirmModal
        title={t`Cancel this run?`}
        message={t`This requests the run to stop; it may take a moment to finish canceling.`}
        confirmButtonText={t`Cancel run`}
        closeButtonText={t`Keep running`}
        opened={isConfirmCancellationModalOpen}
        onClose={closeConfirmModal}
        onConfirm={() => {
          void handleCancel();
          closeConfirmModal();
        }}
      />
    </>
  );
}

function useRunDisabledReason({ source, target, can_run }: Transform) {
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);
  const isDisabledInWorktree = can_run === false && !isDefaultWorktree;
  // a query writes to its own database, which `target` can fail to name
  const databaseId =
    source.type === "query" ? source.query.database : target.database;
  const { data: database } = useGetDatabaseQuery(
    isDisabledInWorktree && databaseId != null ? { id: databaseId } : skipToken,
  );

  if (!isDisabledInWorktree || database == null) {
    return null;
  }
  if (!hasFeature(database, "schemas")) {
    return t`Transforms can't write to this database in a worktree, because the database doesn't support schemas.`;
  }
  if (!database.settings?.["database-transform-table-remapping-enabled"]) {
    return t`Table remapping is turned off for the target database. An admin can turn it on in the settings of the database.`;
  }
  if (!database.settings["database-transform-table-remapping-schema"]?.trim()) {
    return t`No schema for replacement tables is chosen for the target database. An admin can choose one in the settings of the database.`;
  }
  return null;
}

type RunOutputSectionProps = {
  transform: Transform;
};

function RunOutputSection({ transform }: RunOutputSectionProps) {
  if (!transform?.last_run?.message) {
    return null;
  }
  const { status, message } = transform.last_run;
  if (status !== "started" && status !== "succeeded") {
    return null;
  }

  return <LogOutput content={message} />;
}

type TagSectionProps = {
  transform: Transform;
  readOnly?: boolean;
};

function TagSection({ transform, readOnly }: TagSectionProps) {
  const [updateTransform] = useUpdateTransformMutation();
  const { sendErrorToast, sendSuccessToast, sendUndoToast } =
    useMetadataToasts();

  const handleTagListChange = async (
    tagIds: TransformTagId[],
    undoable: boolean = false,
  ) => {
    const prevTagCount = transform.tag_ids?.length ?? 0;
    const isAdding = prevTagCount < tagIds.length;

    const { error } = await updateTransform({
      id: transform.id,
      tag_ids: tagIds,
    });

    if (error) {
      sendErrorToast(t`Failed to update transform tags`);
    } else {
      const undo = async () => {
        const { error } = await updateTransform({
          id: transform.id,
          tag_ids: transform.tag_ids,
        });
        sendUndoToast(error);
      };

      sendSuccessToast(t`Transform tags updated`, undoable ? undo : undefined);
    }

    trackTransformRunTagsUpdated({
      added: isAdding,
      result: error ? "failure" : "success",
      transformId: transform.id,
    });
  };

  return (
    <Stack flex={1} gap="sm">
      <TagMultiSelect
        onChange={handleTagListChange}
        readOnly={readOnly}
        tagIds={transform.tag_ids ?? []}
      />
      <NoActiveJobNote tagIds={transform.tag_ids ?? []} />
    </Stack>
  );
}

type NoActiveJobNoteProps = {
  tagIds: TransformTagId[];
};

function NoActiveJobNote({ tagIds }: NoActiveJobNoteProps) {
  const hasTags = tagIds.length > 0;
  const { data: jobs } = useListTransformJobsQuery(hasTags ? {} : skipToken);

  if (!hasTags || jobs == null) {
    return null;
  }

  const hasActiveJob = jobs.some(
    (job) => job.active && job.tag_ids?.some((tagId) => tagIds.includes(tagId)),
  );
  if (hasActiveJob) {
    return null;
  }

  return (
    <Text c="text-secondary" size="sm" data-testid="no-active-job-note">
      {t`No enabled job runs these tags.`}{" "}
      <Anchor component={Link} to={Urls.transformJobList()} lh="inherit">
        {t`Go to jobs`}
      </Anchor>
    </Text>
  );
}
