import { useCallback } from "react";

import { useMetabaseProviderPropsStore } from "embedding-sdk-package/lib/provider-props-store";

/**
 * Whether the viewer can run the HTTP action `entityId` names in the current
 * data app. Outside a data app, no HTTP action is executable. A `null` entity
 * ID, for a query or implicit action, is always executable.
 *
 * `markDenied` makes the action not executable for every hook of the app.
 */
export function useCanExecuteAction(entityId: string | null): {
  canExecute: boolean;
  markDenied: () => void;
} {
  const {
    state: {
      internalProps: { dataApp },
    },
    store,
  } = useMetabaseProviderPropsStore();

  const canExecute =
    entityId === null ||
    (dataApp?.runnableActions?.includes(entityId) ?? false);

  const markDenied = useCallback(() => {
    const current = store.getState().internalProps.dataApp;

    if (
      entityId === null ||
      current === null ||
      current === undefined ||
      current.runnableActions === undefined
    ) {
      return;
    }

    store.updateInternalProps({
      dataApp: {
        ...current,
        runnableActions: current.runnableActions.filter(
          (id) => id !== entityId,
        ),
      },
    });
  }, [entityId, store]);

  return { canExecute, markDenied };
}
