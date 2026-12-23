import { useCallback, useEffect, useRef, useState } from "react";

import type { OAuthGrant } from "metabase-types/api";

type ClientId = OAuthGrant["client_id"];

type FocusTarget =
  | { type: "revoke-button"; clientId: ClientId }
  | { type: "empty-state" };

type UseRevokeFocusOptions = {
  grants: OAuthGrant[] | undefined;
  revokingClientId: ClientId | undefined;
};

/**
 * Puts keyboard focus back in the list after a revoke, where the confirm dialog can't return it: every Revoke access
 * button is disabled while a revoke runs, and a revoked app's card goes away. Call `keepFocusOn` when a revoke starts
 * and `moveFocusPast` when it succeeds; focus lands once no revoke runs, on the app's own button or on the next app's,
 * else the previous app's, else the empty state. Give each card's button `getRevokeButtonRef(clientId)` and the empty
 * state `emptyStateRef`.
 */
export function useRevokeFocus({
  grants,
  revokingClientId,
}: UseRevokeFocusOptions) {
  const revokeButtons = useRef(new Map<ClientId, HTMLButtonElement>());
  const emptyStateRef = useRef<HTMLDivElement>(null);
  const [focusTarget, setFocusTarget] = useState<FocusTarget>();

  useEffect(() => {
    if (focusTarget == null || revokingClientId != null) {
      return;
    }
    const element =
      focusTarget.type === "empty-state"
        ? emptyStateRef.current
        : revokeButtons.current.get(focusTarget.clientId);
    // The empty state shows only once the list refreshes without the revoked app, so its target waits for `grants`.
    if (element) {
      element.focus();
      setFocusTarget(undefined);
    }
  }, [focusTarget, revokingClientId, grants]);

  const keepFocusOn = useCallback((clientId: ClientId) => {
    setFocusTarget({ type: "revoke-button", clientId });
  }, []);

  const moveFocusPast = useCallback(
    (clientId: ClientId) => {
      setFocusTarget(getTargetPast(grants ?? [], clientId));
    },
    [grants],
  );

  const getRevokeButtonRef = useCallback(
    (clientId: ClientId) => (button: HTMLButtonElement | null) => {
      if (button) {
        revokeButtons.current.set(clientId, button);
      } else {
        revokeButtons.current.delete(clientId);
      }
    },
    [],
  );

  return { keepFocusOn, moveFocusPast, getRevokeButtonRef, emptyStateRef };
}

function getTargetPast(grants: OAuthGrant[], clientId: ClientId): FocusTarget {
  const index = grants.findIndex((grant) => grant.client_id === clientId);
  const neighbour = grants[index + 1] ?? grants[index - 1];
  return neighbour
    ? { type: "revoke-button", clientId: neighbour.client_id }
    : { type: "empty-state" };
}
