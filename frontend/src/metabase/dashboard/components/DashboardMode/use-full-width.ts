import { setDashboardAttributes } from "metabase/dashboard/actions";
import { trackDashboardWidthChange } from "metabase/dashboard/analytics";
import { getDashboard } from "metabase/dashboard/selectors";
import { useDispatch, useSelector } from "metabase/redux";

/** PROTOTYPE: whether the dashboard being edited takes the full width, and how to change it. */
export function useFullWidth(): [boolean, (isFullWidth: boolean) => void] {
  const dispatch = useDispatch();
  const dashboard = useSelector(getDashboard);
  const setIsFullWidth = (isFullWidth: boolean) => {
    if (!dashboard) {
      return;
    }
    const width = isFullWidth ? "full" : "fixed";
    dispatch(
      setDashboardAttributes({ id: dashboard.id, attributes: { width } }),
    );
    trackDashboardWidthChange(dashboard.id, width);
  };
  return [dashboard?.width === "full", setIsFullWidth];
}
