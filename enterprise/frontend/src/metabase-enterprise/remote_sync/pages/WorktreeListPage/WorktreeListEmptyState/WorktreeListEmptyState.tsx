import { t } from "ttag";

import { FeatureEmptyState } from "metabase/common/data-studio/components/FeatureEmptyState";
import { getIsReadWrite } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { Button, Flex } from "metabase/ui";

type WorktreeListEmptyStateProps = {
  onCreate: () => void;
};

export function WorktreeListEmptyState({
  onCreate,
}: WorktreeListEmptyStateProps) {
  const isReadWrite = useSelector(getIsReadWrite);

  return (
    <FeatureEmptyState
      title={
        isReadWrite
          ? t`Work on a branch without touching the main one`
          : t`See a branch without touching the main one`
      }
      description={
        isReadWrite
          ? t`A worktree checks out a branch of your repository next to the main one. Make changes there, push them, and merge them when they’re ready.`
          : t`A worktree checks out a branch of your repository next to the main one. Pull it to see what the branch holds.`
      }
      actions={
        <Flex>
          <Button variant="filled" onClick={onCreate}>
            {t`Create a worktree`}
          </Button>
        </Flex>
      }
      features={
        isReadWrite
          ? [
              {
                icon: "git_branch",
                title: t`Any branch`,
                description: t`Check out an existing branch or create a new one`,
              },
              {
                icon: "lock",
                title: t`Isolated`,
                description: t`Changes stay in the worktree until you push them`,
              },
              {
                icon: "arrow_down",
                title: t`Pull and push`,
                description: t`Sync the worktree with its branch like the main one`,
              },
              {
                icon: "person",
                title: t`Shared`,
                description: t`Several users can work in the same worktree`,
              },
            ]
          : [
              {
                icon: "git_branch",
                title: t`Any branch`,
                description: t`Check out any existing branch`,
              },
              {
                icon: "lock",
                title: t`Read-only`,
                description: t`Synced content can’t be edited, as on the main branch`,
              },
              {
                icon: "arrow_down",
                title: t`Pull`,
                description: t`Pull the worktree’s branch whenever it changes`,
              },
              {
                icon: "person",
                title: t`Shared`,
                description: t`Several users can look at the same worktree`,
              },
            ]
      }
    />
  );
}
