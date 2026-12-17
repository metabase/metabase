import { msgid, ngettext, t } from "ttag";

// eslint-disable-next-line boundaries/element-types -- PROTOTYPE: to ship this, the caching policy's parts come from the caching plugin
import { useSaveStrategy } from "metabase/admin/performance/hooks/useSaveStrategy";
import { ActionButton } from "metabase/common/components/ActionButton";
import { useDashboardContext } from "metabase/dashboard/context/context";
import {
  getDashboard,
  getMissingRequiredParameters,
} from "metabase/dashboard/selectors";
import { useRegisterShortcut } from "metabase/palette/hooks/useRegisterShortcut";
import { useDispatch, useSelector } from "metabase/redux";
import { dismissAllUndo } from "metabase/redux/undo";
import { useMaybeLocation } from "metabase/router";
import { Tooltip } from "metabase/ui";
import type { UiParameter } from "metabase-lib/v1/parameters/types";

export const SaveEditButton = () => {
  const dispatch = useDispatch();
  // The SDK renders the dashboard header outside the app router, and has no URL
  // hash to strip, so leaving edit mode there simply skips the navigation.
  const location = useMaybeLocation() ?? undefined;
  const { updateDashboardAndCards, onRefreshPeriodChange } =
    useDashboardContext();

  const missingRequiredParameters = useSelector(getMissingRequiredParameters);

  const disabledSaveTooltip = getDisabledSaveButtonTooltip(
    missingRequiredParameters,
  );
  const isSaveDisabled = missingRequiredParameters.length > 0;

  // PROTOTYPE (Version D): the caching policy picked in the dashboard's settings menu
  const dashboard = useSelector(getDashboard);
  const cacheStrategy = dashboard?.prototypeCacheStrategy;
  const saveCacheStrategy = useSaveStrategy(
    typeof dashboard?.id === "number" ? dashboard.id : null,
    "dashboard",
  );

  const onSave = async () => {
    // optimistically dismissing all the undos before the saving has finished
    // clicking on them wouldn't do anything at this moment anyway
    dispatch(dismissAllUndo());
    if (cacheStrategy) {
      await saveCacheStrategy(cacheStrategy);
    }
    await updateDashboardAndCards(location);
    onRefreshPeriodChange(null);
  };

  useRegisterShortcut([
    {
      id: "dashboard-save",
      perform: onSave,
    },
  ]);

  return (
    <Tooltip key="save" label={disabledSaveTooltip} disabled={!isSaveDisabled}>
      <span>
        <ActionButton
          actionFn={onSave}
          variant="on-dark-primary"
          normalText={t`Save`}
          activeText={t`Saving…`}
          failedText={t`Save failed`}
          successText={t`Saved`}
          disabled={isSaveDisabled}
          data-testid="save-edit-button"
        />
      </span>
    </Tooltip>
  );
};

function getDisabledSaveButtonTooltip(
  missingRequiredParams: UiParameter[],
): string {
  if (!missingRequiredParams.length) {
    return "";
  }

  const names = missingRequiredParams
    .map((param) => `"${param.name}"`)
    .join(", ");

  return ngettext(
    msgid`The ${names} parameter requires a default value but none was provided.`,
    `The ${names} parameters require default values but none were provided.`,
    missingRequiredParams.length,
  );
}
