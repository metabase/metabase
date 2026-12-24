import { t } from "ttag";

import { getIsReadWrite } from "metabase/common/remote-sync/selectors";
import {
  Form,
  FormCheckbox,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import { useSelector } from "metabase/redux";
import { Button, FocusTrap, Modal, Stack, Text } from "metabase/ui";
import { useDeleteWorktreeMutation } from "metabase-enterprise/api";
import type { RemoteSyncWorktree } from "metabase-types/api";

type DeleteWorktreeValues = {
  drop_isolation_schema: boolean;
};

const INITIAL_VALUES: DeleteWorktreeValues = {
  drop_isolation_schema: false,
};

type DeleteWorktreeModalProps = {
  worktree: RemoteSyncWorktree;
  onDelete: () => void;
  onClose: () => void;
};

export function DeleteWorktreeModal({
  worktree,
  onDelete,
  onClose,
}: DeleteWorktreeModalProps) {
  return (
    <Modal
      title={t`Delete the worktree for ${worktree.branch}?`}
      opened
      onClose={onClose}
    >
      <FocusTrap.InitialFocus />
      <DeleteWorktreeForm
        worktree={worktree}
        onDelete={onDelete}
        onClose={onClose}
      />
    </Modal>
  );
}

type DeleteWorktreeFormProps = {
  worktree: RemoteSyncWorktree;
  onDelete: () => void;
  onClose: () => void;
};

function DeleteWorktreeForm({
  worktree,
  onDelete,
  onClose,
}: DeleteWorktreeFormProps) {
  const [deleteWorktree] = useDeleteWorktreeMutation();
  const isReadWrite = useSelector(getIsReadWrite);

  const handleSubmit = async (values: DeleteWorktreeValues) => {
    await deleteWorktree({ id: worktree.id, ...values }).unwrap();
    onDelete();
  };

  return (
    <FormProvider initialValues={INITIAL_VALUES} onSubmit={handleSubmit}>
      <Form>
        <Stack gap="lg">
          <Text>
            {isReadWrite
              ? t`Its changes that aren’t pushed are lost. The branch stays in the repository.`
              : t`Its content is deleted, including anything created or changed in it. The branch stays in the repository.`}
          </Text>
          {worktree.isolation_schema && (
            <FormCheckbox
              name="drop_isolation_schema"
              label={t`Also delete the schema ${worktree.isolation_schema}`}
              description={t`Everything in this schema is deleted from every database where transforms ran in this worktree.`}
            />
          )}
        </Stack>
        <Modal.Footer>
          <FormErrorMessage flex={1} />
          <Button onClick={onClose}>{t`Cancel`}</Button>
          <FormSubmitButton
            label={t`Delete worktree`}
            variant="filled"
            color="negative"
          />
        </Modal.Footer>
      </Form>
    </FormProvider>
  );
}
