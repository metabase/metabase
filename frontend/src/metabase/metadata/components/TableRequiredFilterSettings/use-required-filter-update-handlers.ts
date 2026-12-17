import { t } from "ttag";

import { useUpdateTableMutation } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { useMetadataToasts } from "metabase/common/hooks";
import type {
  Field,
  SegmentId,
  Table,
  TableRequiredFilterDefault,
  UpdateTableRequest,
} from "metabase-types/api";

import { canHaveDefaultValue } from "./utils";

type TableChanges = Omit<UpdateTableRequest, "id">;

type UseRequiredFilterUpdateHandlersOpts = {
  table: Table;
  onUpdate?: () => void;
};

export function useRequiredFilterUpdateHandlers({
  table,
  onUpdate,
}: UseRequiredFilterUpdateHandlersOpts) {
  const [updateTable] = useUpdateTableMutation();
  const { sendErrorToast, sendSuccessToast, sendUndoToast } =
    useMetadataToasts();

  const update = async (
    changes: TableChanges,
    successMessage: string,
    undoChanges?: TableChanges,
  ) => {
    const { error } = await updateTable({ id: table.id, ...changes });

    if (error) {
      sendErrorToast(
        getErrorMessage(error, t`Failed to update required filter`),
      );
      return;
    }

    onUpdate?.();
    const undo =
      undoChanges &&
      (async () => {
        const { error } = await updateTable({ id: table.id, ...undoChanges });
        if (!error) {
          onUpdate?.();
        }
        sendUndoToast(error);
      });
    sendSuccessToast(successMessage, undo);
  };

  // No undo: each change of the field moves the time the rule starts, and
  // undo cannot move it back.
  const handleFieldChange = (field: Field | null) => {
    const changes: TableChanges =
      field == null || canHaveDefaultValue(field)
        ? { required_filter_field_id: field?.id ?? null }
        : { required_filter_field_id: field.id, required_filter_default: null };
    return update(changes, t`Required field updated`);
  };

  const handleDefaultValueChange = (value: TableRequiredFilterDefault | null) =>
    update({ required_filter_default: value }, t`Default value updated`, {
      required_filter_default: table.required_filter_default ?? null,
    });

  const handleDefaultSegmentChange = (segmentId: SegmentId | null) =>
    update({ default_segment_id: segmentId }, t`Default segment updated`, {
      default_segment_id: table.default_segment_id ?? null,
    });

  return {
    handleFieldChange,
    handleDefaultValueChange,
    handleDefaultSegmentChange,
  };
}
