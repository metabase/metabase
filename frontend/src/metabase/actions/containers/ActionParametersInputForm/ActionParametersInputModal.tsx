import { t } from "ttag";

import { EmptyState } from "metabase/common/components/EmptyState";
import { Modal, Text } from "metabase/ui";

import type { ActionParametersInputFormProps } from "./ActionParametersInputForm";
import ActionParametersInputForm from "./ActionParametersInputForm";

interface ModalProps {
  opened: boolean;
  title: string;
  showConfirmMessage?: boolean;
  showEmptyState: boolean;
  confirmMessage?: string;
  onClose: () => void;
}

export type ActionParametersInputModalProps = ModalProps &
  ActionParametersInputFormProps;

function ActionParametersInputModal({
  opened,
  showConfirmMessage,
  showEmptyState,
  title,
  confirmMessage,
  onClose,
  ...formProps
}: ActionParametersInputModalProps) {
  return (
    <Modal
      data-testid="action-parameters-input-modal"
      opened={opened}
      title={title}
      size="lg"
      density="relaxed"
      onClose={onClose}
    >
      {showEmptyState ? (
        <EmptyState message={t`Choose a record to update`} />
      ) : (
        <>
          {showConfirmMessage && <ConfirmMessage message={confirmMessage} />}
          <ActionParametersInputForm {...formProps} />
        </>
      )}
    </Modal>
  );
}

const ConfirmMessage = ({ message }: { message?: string }) => (
  <Text mb="xl">{message ?? t`This action cannot be undone.`}</Text>
);

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default ActionParametersInputModal;
