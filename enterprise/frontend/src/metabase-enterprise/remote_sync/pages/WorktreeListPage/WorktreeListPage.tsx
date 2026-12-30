import { useState } from "react";
import { t } from "ttag";

import { NotFound } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { TreeTableSkeletonSwap } from "metabase/common/components/TreeTableSkeletonSwap";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import {
  getIsDefaultWorktree,
  getIsSyncUiVisible,
} from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { Button, Icon, Stack } from "metabase/ui";
import { useListWorktreesQuery } from "metabase-enterprise/api";
import type { RemoteSyncWorktree } from "metabase-types/api";

import { CreateWorktreeModal } from "./CreateWorktreeModal";
import { DeleteWorktreeModal } from "./DeleteWorktreeModal";
import { MainBranchSection } from "./MainBranchSection";
import { WorktreeListEmptyState } from "./WorktreeListEmptyState";
import { WorktreeTable } from "./WorktreeTable";
import { useWorktreeCheckout } from "./hooks";

export function WorktreeListPage() {
  const isVisible = useSelector(getIsSyncUiVisible);

  if (!isVisible) {
    return <NotFound />;
  }

  return <WorktreeList />;
}

function WorktreeList() {
  const [isCreateModalOpened, setIsCreateModalOpened] = useState(false);
  const [worktreeToDelete, setWorktreeToDelete] =
    useState<RemoteSyncWorktree | null>(null);
  const { data: worktrees = [], isLoading, error } = useListWorktreesQuery();
  const nonDefaultWorktrees = worktrees.filter(
    (worktree) => !worktree.is_default,
  );
  const { currentWorktree, checkout, leave, checkoutModal } =
    useWorktreeCheckout();
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);

  const handleCreate = async (worktree: RemoteSyncWorktree) => {
    setIsCreateModalOpened(false);
    await checkout(worktree.id);
  };

  const handleCheckout = (worktree: RemoteSyncWorktree) =>
    checkout(worktree.id);

  if (error) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  const isEmpty = !isLoading && nonDefaultWorktrees.length === 0;

  return (
    <PageContainer data-testid="worktree-list" gap={0}>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>{t`Worktrees`}</DataStudioBreadcrumbs>
        }
      />
      {isEmpty ? (
        <WorktreeListEmptyState onCreate={() => setIsCreateModalOpened(true)} />
      ) : (
        <Stack gap="xl">
          <MainBranchSection
            isCheckedOut={isDefaultWorktree}
            onCheckout={leave}
          />
          <TitleSection
            label={t`Worktrees`}
            description={t`Other branches, checked out next to the main one. Changes stay in a worktree until you push them.`}
            actions={
              <Button
                variant="filled"
                leftSection={<Icon name="add" />}
                onClick={() => setIsCreateModalOpened(true)}
              >{t`New`}</Button>
            }
          >
            <TreeTableSkeletonSwap
              loading={isLoading}
              rowCount={nonDefaultWorktrees.length}
              columnWidths={[0.3, 0.2, 0.2, 0.25, 0.05]}
            >
              <WorktreeTable
                worktrees={nonDefaultWorktrees}
                currentWorktreeId={currentWorktree?.id ?? null}
                onCheckout={handleCheckout}
                onDelete={setWorktreeToDelete}
              />
            </TreeTableSkeletonSwap>
          </TitleSection>
        </Stack>
      )}
      <CreateWorktreeModal
        opened={isCreateModalOpened}
        onCreate={handleCreate}
        onClose={() => setIsCreateModalOpened(false)}
      />
      {worktreeToDelete != null && (
        <DeleteWorktreeModal
          worktree={worktreeToDelete}
          onDelete={() => setWorktreeToDelete(null)}
          onClose={() => setWorktreeToDelete(null)}
        />
      )}
      {checkoutModal}
    </PageContainer>
  );
}
