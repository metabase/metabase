import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import { useListTransformJobsQuery } from "metabase/api";
import { DateTime } from "metabase/common/components/DateTime";
import { ForwardRefLink } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import { useSetting } from "metabase/settings";
import { LockedTransformsBanner } from "metabase/transforms/components/LockedTransformsBanner/LockedTransformsBanner";
import { TransformBadge } from "metabase/transforms/components/TransformBadge/TransformBadge";
import { TransformsHeader } from "metabase/transforms/components/TransformsHeader";
import { canCreateTransformJobs } from "metabase/transforms/selectors";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Button,
  Card,
  Ellipsified,
  Flex,
  Icon,
  Stack,
  TextInput,
  Tooltip,
  TreeTable,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { TransformJob } from "metabase-types/api";

import { JobListMoreMenu } from "../../components/JobListMoreMenu";
import {
  JobModal,
  type JobModalState,
  JobMoreMenu,
} from "../../components/JobMoreMenu";

export const JobListPage = () => {
  const navigate = useNavigate();
  const [searchQuery, setSearchQuery] = useState("");
  const [jobModal, setJobModal] = useState<JobModalState>();

  const isAdmin = useSelector(getUserIsAdmin);
  const canCreateJobs = useSelector(canCreateTransformJobs);
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);

  const { data: jobs = [], error, isLoading } = useListTransformJobsQuery({});

  const handleRowActivate = useCallback(
    (row: { original: TransformJob }) => {
      navigate(Urls.transformJob(row.original.id));
    },
    [navigate],
  );

  const isMeterLocked = useSetting("transforms-meter-locked");
  const jobColumnDef = useMemo<TreeTableColumnDef<TransformJob>[]>(
    () => [
      {
        id: "name",
        accessorKey: "name",
        header: t`Name`,
        minWidth: 120,
        cell: ({ row }) => <Ellipsified>{row.original.name}</Ellipsified>,
      },
      {
        id: "last_run",
        accessorFn: (job) => job.last_run?.start_time,
        header: t`Last Run`,
        minWidth: 120,
        cell: ({ row }) =>
          row.original.last_run ? (
            <Ellipsified>
              {row.original.last_run.status === "failed"
                ? t`Failed`
                : t`Last run`}{" "}
              <DateTime value={row.original.last_run.start_time} />
            </Ellipsified>
          ) : null,
      },
      {
        id: "status",
        maxWidth: 200,
        cell: ({ row }) =>
          isMeterLocked || !row.original.active ? (
            <TransformBadge bg="background_page-secondary">
              {t`Disabled`}
            </TransformBadge>
          ) : null,
      },
      {
        id: "actions",
        header: "",
        width: 48,
        cell: ({ row }) =>
          row.original.can_write ? (
            <JobMoreMenu job={row.original} onOpenModal={setJobModal} />
          ) : null,
      },
    ],
    [isMeterLocked],
  );

  const treeTableInstance = useTreeTableInstance({
    data: jobs,
    columns: jobColumnDef,
    getNodeId: (node) => String(node.id),
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    onRowActivate: handleRowActivate,
  });

  let emptyMessage = null;
  if (jobs.length === 0) {
    emptyMessage = t`No jobs yet`;
  } else if (searchQuery) {
    emptyMessage = t`No jobs found`;
  }

  if (error) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  return (
    <PageContainer data-testid="transforms-job-list" gap={0}>
      <TransformsHeader />
      <Stack style={{ overflow: "hidden" }}>
        {isMeterLocked && <LockedTransformsBanner />}
        <Flex gap="0.5rem">
          <TextInput
            placeholder={t`Search...`}
            leftSection={<Icon name="search" />}
            bdrs="sm"
            flex="1"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
          />
          {canCreateJobs ? (
            <Button
              leftSection={<Icon name="add" />}
              component={ForwardRefLink}
              to={Urls.newTransformJob()}
            >{t`New`}</Button>
          ) : (
            <Tooltip
              label={
                isRemoteSyncReadOnly
                  ? t`Jobs can't be created while synced content is read-only here`
                  : t`You don't have permission to create jobs`
              }
            >
              <Button leftSection={<Icon name="add" />} disabled>
                {t`New`}
              </Button>
            </Tooltip>
          )}
          {isAdmin && jobs.length > 0 && <JobListMoreMenu jobs={jobs} />}
        </Flex>

        <Flex direction="column" flex={1} mih={0}>
          <Card withBorder p={0}>
            {isLoading ? (
              <TreeTableSkeleton columnWidths={[0.55, 0.3, 0.1, 0.05]} />
            ) : (
              <TreeTable
                instance={treeTableInstance}
                emptyState={
                  emptyMessage ? <ListEmptyState label={emptyMessage} /> : null
                }
                onRowClick={handleRowActivate}
              />
            )}
          </Card>
        </Flex>
      </Stack>
      <JobModal modal={jobModal} onClose={() => setJobModal(undefined)} />
    </PageContainer>
  );
};
