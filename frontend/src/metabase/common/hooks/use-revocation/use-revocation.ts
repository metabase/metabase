import { type ReactNode, useCallback } from "react";
import { useLatest } from "react-use";
import { t } from "ttag";

import { findErrorMessage } from "metabase/api/utils";
import { useConfirmation } from "metabase/common/hooks/use-confirmation";
import { useDispatch } from "metabase/redux";
import { addUndo } from "metabase/redux/undo";
import { isObject } from "metabase-types/guards/common";

type RevokeTrigger<TRequest, TResult> = (request: TRequest) => {
  unwrap: () => Promise<TResult>;
};

/** Functions, not strings, so each caller can word them for the request and keep its own `ngettext` call. */
type RevocationMessages<TRequest> = {
  /** Shown after a revoke that succeeded. */
  revoked: (count: number, request: TRequest) => string;
  /** Shown when the request failed without a message from the server: it never answered, or answered with none. */
  failed: (request: TRequest) => string;
};

/** A revoke that leaves nothing behind. */
type CompleteRevocation<TRequest> = {
  revoke: RevokeTrigger<TRequest, { revoked: number; remaining?: never }>;
  messages: RevocationMessages<TRequest> & { raced?: never };
};

/** A revoke that can leave behind items that appeared while it ran, and reports them as `remaining`. */
type RacingRevocation<TRequest> = {
  revoke: RevokeTrigger<TRequest, { revoked: number; remaining: number }>;
  messages: RevocationMessages<TRequest> & {
    /** Shown as a warning when `remaining` is above zero. */
    raced: (remaining: number, request: TRequest) => string;
  };
};

type RevokeConfirmation<TRequest> = {
  title: string;
  message: ReactNode;
  request: TRequest;
};

type UseRevocationOptions<TRequest> = (
  | CompleteRevocation<TRequest>
  | RacingRevocation<TRequest>
) & {
  onRevoked?: (request: TRequest) => void;
};

/**
 * A confirm dialog that, once confirmed, runs `revoke` and reports in toasts what it revoked, what reappeared while it
 * ran, or why it failed.
 */
export function useRevocation<TRequest>({
  revoke,
  messages,
  onRevoked,
}: UseRevocationOptions<TRequest>) {
  const dispatch = useDispatch();
  const { modalContent: confirmModal, show: showConfirm } = useConfirmation();
  const messagesRef = useLatest(messages);

  const run = useCallback(
    async (request: TRequest) => {
      try {
        const { revoked, remaining = 0 } = await revoke(request).unwrap();
        const { raced } = messagesRef.current;
        dispatch(
          addUndo({ message: messagesRef.current.revoked(revoked, request) }),
        );
        if (remaining > 0 && raced) {
          dispatch(
            addUndo({
              variant: "warning",
              message: raced(remaining, request),
            }),
          );
        }
        onRevoked?.(request);
      } catch (error) {
        // Only the response body: a failure with no response is an `Error` whose own message, such as "Failed to
        // fetch", doesn't say what failed.
        const serverMessage = isObject(error)
          ? findErrorMessage(error.data)
          : undefined;
        dispatch(
          addUndo({
            variant: "negative",
            message: serverMessage ?? messagesRef.current.failed(request),
          }),
        );
      }
    },
    [dispatch, messagesRef, onRevoked, revoke],
  );

  const confirmRevoke = useCallback(
    ({ title, message, request }: RevokeConfirmation<TRequest>) => {
      showConfirm({
        title,
        message,
        confirmButtonText: t`Revoke`,
        onConfirm: () => run(request),
      });
    },
    [run, showConfirm],
  );

  return { confirmModal, confirmRevoke };
}
