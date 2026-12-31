import { useRef } from "react";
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

import { isRelativeDateDefault, isRelativeDateField } from "./utils";

type TableChanges = Omit<UpdateTableRequest, "id">;

type UseRequiredFilterUpdateHandlersOpts = {
  table: Table;
  onUpdate?: () => void;
};

export function useRequiredFilterUpdateHandlers({
  table,
  onUpdate,
}: UseRequiredFilterUpdateHandlersOpts) {
  const [updateTable, { isLoading: isUpdating }] = useUpdateTableMutation();
  const mutationIdRef = useRef(0);
  const isUpdatingRef = useRef(false);
  const { sendErrorToast, sendSuccessToast, sendUndoToast } =
    useMetadataToasts();

  const runUpdate = async (
    changes: TableChanges,
    expectedMutationId?: number,
  ): Promise<{ mutationId: number; error: unknown } | null> => {
    if (
      isUpdatingRef.current ||
      (expectedMutationId !== undefined &&
        mutationIdRef.current !== expectedMutationId)
    ) {
      return null;
    }

    isUpdatingRef.current = true;
    mutationIdRef.current += 1;
    const mutationId = mutationIdRef.current;

    try {
      const { error } = await updateTable({ id: table.id, ...changes });
      return { mutationId, error };
    } finally {
      isUpdatingRef.current = false;
    }
  };

  const update = async (
    changes: TableChanges,
    successMessage: string,
    undoChanges?: TableChanges,
  ) => {
    const result = await runUpdate(changes);
    if (result === null) {
      return;
    }

    if (result.error) {
      sendErrorToast(
        getErrorMessage(result.error, t`Failed to update required filter`),
      );
      return;
    }

    onUpdate?.();
    const undo =
      undoChanges &&
      (async () => {
        const undoResult = await runUpdate(undoChanges, result.mutationId);
        if (undoResult === null) {
          return;
        }
        if (!undoResult.error) {
          onUpdate?.();
        }
        sendUndoToast(undoResult.error);
      });
    sendSuccessToast(successMessage, undo);
  };

  // No undo: each change of the field moves the time the rule starts, and
  // undo cannot move it back.
  const handleFieldChange = (field: Field | null) => {
    const { changes, successMessage } = getFieldChangeUpdate(table, field);
    return update(changes, successMessage);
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
    isUpdating,
    handleFieldChange,
    handleDefaultValueChange,
    handleDefaultSegmentChange,
  };
}

function getFieldChangeUpdate(table: Table, field: Field | null) {
  const currentField = table.fields?.find(
    (candidate) => candidate.id === table.required_filter_field_id,
  );
  const currentDefault = table.required_filter_default;
  const canKeepDefault =
    field !== null &&
    currentField !== undefined &&
    isRelativeDateField(currentField) &&
    isRelativeDateField(field) &&
    currentDefault != null &&
    isRelativeDateDefault(currentDefault);
  const changes: TableChanges = canKeepDefault
    ? { required_filter_field_id: field.id }
    : {
        required_filter_field_id: field?.id ?? null,
        required_filter_default: null,
      };
  const successMessage =
    currentDefault != null && !canKeepDefault
      ? t`Required field updated and default value removed`
      : t`Required field updated`;
  return { changes, successMessage };
}
