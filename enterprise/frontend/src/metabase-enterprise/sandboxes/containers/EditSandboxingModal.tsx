import { useState } from "react";
import { t } from "ttag";

import {
  skipToken,
  useGetGroupTableAccessPolicyQuery,
  useListUserAttributesQuery,
} from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import type { ModalComponentProps } from "metabase/common/components/ModalRoute";
import { getGroupsBasePath } from "metabase/permissions";
import { useDispatch, useSelector } from "metabase/redux";
import { Modal } from "metabase/ui";
import { parseIntParam } from "metabase/urls";
import { getSandboxDraft } from "metabase-enterprise/sandboxes/selectors";

import { updatePolicy, updateTableSandboxingPermission } from "../actions";
import EditSandboxingModal from "../components/EditSandboxingModal";
import type { SandboxDraft } from "../types";

type EditSandboxingModalBodyProps = ModalComponentProps & {
  onEditingChange: (isEditing: boolean) => void;
};

const EditSandboxingModalBody = ({
  params,
  location,
  onClose,
  onEditingChange,
}: EditSandboxingModalBodyProps) => {
  const dispatch = useDispatch();

  const groupId = parseIntParam(params.groupId);
  const tableId = parseIntParam(params.tableId);
  const databaseId = parseIntParam(params.databaseId);

  const {
    data: fetchedPolicy,
    isFetching: isPoliciesLoading,
    error: policiesError,
  } = useGetGroupTableAccessPolicyQuery(
    tableId == null || groupId == null
      ? skipToken
      : {
          group_id: groupId,
          table_id: tableId,
        },
    // The modal builds its state from this read once, so a cached read would show a sandbox as it was.
    { refetchOnMountOrArgChange: true },
  );

  const {
    data: attributes = [],
    isLoading: isAttributesLoading,
    error: attributesError,
  } = useListUserAttributesQuery();

  const draftPolicy = useSelector((state) =>
    groupId != null && tableId != null
      ? getSandboxDraft(state, { params: { groupId, tableId } })
      : undefined,
  );

  if (groupId == null || tableId == null || databaseId == null) {
    return <LoadingAndErrorWrapper error={t`Invalid table id`} />;
  }

  const isLoading = isPoliciesLoading || isAttributesLoading;
  const error = policiesError || attributesError;

  if (error) {
    return <LoadingAndErrorWrapper error={error} />;
  }

  if (isLoading) {
    return <LoadingAndErrorWrapper loading />;
  }

  const handleSave = (draft: SandboxDraft) => {
    dispatch(updatePolicy(draft));
    dispatch(
      updateTableSandboxingPermission({
        groupId,
        entityId: { databaseId, schemaName: params.schemaName, tableId },
        // the modal is mounted under both permissions editor views; only
        // permission post-actions read the view
        view: location.pathname.startsWith(getGroupsBasePath())
          ? "group"
          : "database",
      }),
    );
    onClose();
  };

  return (
    <EditSandboxingModal
      policy={fetchedPolicy ?? undefined}
      draft={draftPolicy}
      attributes={attributes || []}
      params={{ groupId, tableId }}
      onCancel={onClose}
      onSave={handleSave}
      onEditingChange={onEditingChange}
    />
  );
};

const HIDDEN_MODAL_STYLES = { root: { display: "none" } };

const EditSandboxingModalContainer = ({
  params,
  location,
  onClose,
}: ModalComponentProps) => {
  const [isEditing, setIsEditing] = useState(false);

  return (
    // Hide rather than close: a closed `Modal` unmounts the editor and the policy's draft.
    <Modal
      opened
      styles={isEditing ? HIDDEN_MODAL_STYLES : undefined}
      density="relaxed"
      withCloseButton={false}
      title={t`Configure row and column security for this table`}
      onClose={onClose}
    >
      <EditSandboxingModalBody
        params={params}
        location={location}
        onClose={onClose}
        onEditingChange={setIsEditing}
      />
    </Modal>
  );
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default EditSandboxingModalContainer;
